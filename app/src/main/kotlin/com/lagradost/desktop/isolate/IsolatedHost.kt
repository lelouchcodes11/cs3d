package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.TextNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.web.WebCookies
import com.lagradost.nicehttp.requestCreator
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
    private const val MEMORY_LIMIT = 1_536L * 1024 * 1024

    /** What an extension in the sandbox is made of: where its file is, and what the repository calls it */
    class Spec(val path: String, val internalName: String, val url: String?)

    private val startLock = Mutex()
    private val loaded = LinkedHashMap<String, Spec>()
    private val browsers = Semaphore(2)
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
    @Volatile private var peer: RpcPeer? = null
    // only published after ping, settings sync, and extension reload finish so concurrent callers wait on starting instead of using a half-started sandbox
    @Volatile private var ready: RpcPeer? = null
    @Volatile private var settingsHash = 0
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

    /** The sandbox process, started (or started again after it ended). Null when it cannot be started here: the extensions then run in the app. */
    private suspend fun ensureRunning(): RpcPeer? {
        ready?.takeIf { !it.isClosed && process?.isAlive() == true }?.let { return it }
        val start = synchronized(this) {
            starting?.takeIf { it.isActive } ?: startScope.async { startLock.withLock { startAndReload() } }.also { starting = it }
        }
        return start.await()
    }

    private suspend fun startAndReload(): RpcPeer? {
        ready?.takeIf { !it.isClosed && process?.isAlive() == true }?.let { return it }
        // a start that just failed is not repeated for every extension that loads (twenty of them made twenty processes that died the same way): it is tried again after a pause
        if (failedStarts > 0 && System.currentTimeMillis() - lastFailedStart < pauseAfterFailure()) return null
        val started = try {
            start()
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
        // after a restart the extensions that were in it are loaded again
        val specs = synchronized(loaded) { loaded.values.toList() }
        for (spec in specs) {
            try {
                started.call("loadPlugin", loadBody(spec), 120_000)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "${spec.internalName} did not load again: $t")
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
            RemoteBrowserHost.closeFor(null)
            reportEnd(child, reason)
        }
        peer = rpc
        settingsHash = 0
        lastSentSettings = null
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
        val readable = LinkedHashSet<File>()
        readable += javaHome
        classpath.forEach { readable += File(it) }
        // the program files of Windows already let every app container read; elsewhere the user owns the folder and can grant
        // what the program may use is checked against Windows' own access lists at every start, not remembered: a runtime or app folder that was replaced (an update, a new
        // build) has lost the rights it had, and a program that cannot read its own Java runtime dies at once. A folder with thousands of files is granted once (the right is
        // inherited by what is in it), a file is granted when it has none.
        fun grantOnce(f: File, write: Boolean): Boolean = AppContainerLauncher.hasAccess(container, f, write) || AppContainerLauncher.grant(container, f, write)
        runCatching { File(workerRoot, "granted.txt").delete() } // the list of an earlier version
        // the program files of Windows already let every app container read; elsewhere the user owns the folder and can grant
        for (f in readable) if (!grantOnce(f, false) && !f.invariantSeparatorsPath.startsWith("C:/Program Files", ignoreCase = true)) Log.w(TAG, "no read access could be granted on ${f.path}")
        check(grantOnce(data, true)) { "the sandbox's folder could not be opened for it" }

        // JNA unpacks its native library into a temporary file at first use; the sandbox's own folder is not the place for code that it loads: the library
        // is put there by the app (checked by size), read only for the container, and loaded from it
        val nativeDir = File(workerRoot, "native").also { it.mkdirs() }
        val dispatch = File(nativeDir, "jnidispatch.dll")
        IsolatedHost::class.java.getResourceAsStream("/com/sun/jna/win32-x86-64/jnidispatch.dll")?.use { input ->
            val bytes = input.readBytes()
            if (!dispatch.isFile || dispatch.length() != bytes.size.toLong()) dispatch.writeBytes(bytes)
        } ?: error("no JNA library in the app")
        // the same for the graphics library: an extension's window (its Cloudflare check page, for one) builds views, and a view makes a paint, which loads it
        // (in the packaged app the library is a file next to the jars, named by -Dskiko.library.path; from the build it is inside a jar)
        val skikoDir = System.getProperty("skiko.library.path")?.let { File(it) }
        for (name in listOf("skiko-windows-x64.dll", "icudtl.dat")) {
            val bytes = IsolatedHost::class.java.getResourceAsStream("/" + name)?.use { it.readBytes() }
                ?: skikoDir?.let { File(it, name) }?.takeIf { it.isFile }?.readBytes() ?: continue
            val target = File(nativeDir, name)
            if (!target.isFile || target.length() != bytes.size.toLong()) target.writeBytes(bytes)
        }
        // and for the TLS library (Conscrypt, the first TLS provider as in the app: HTTP/2 and the handshake the sites know): it unpacks its own library into the temp folder
        // when it is not found, and Windows does not load a file that the sandbox itself wrote (see AppContainerLauncher.MITIGATIONS), so the program never had it
        val conscrypt = File(nativeDir, "conscrypt_openjdk_jni-windows-x86_64.dll")
        IsolatedHost::class.java.getResourceAsStream("/META-INF/native/conscrypt_openjdk_jni-windows-x86_64.dll")?.use { input ->
            val bytes = input.readBytes()
            if (!conscrypt.isFile || conscrypt.length() != bytes.size.toLong()) conscrypt.writeBytes(bytes)
        } ?: Log.w(TAG, "no Conscrypt library in the app: the sandbox uses the Java TLS")
        grantOnce(nativeDir, false)

        val argFile = File(workerRoot, "worker.args")
        // the program's options with [d] as its data folder and [t] as its temporary one (the start-up archive is made with the same ones, see WorkerCds)
        fun options(d: File, t: File): List<String> = listOf(
            "-Xms64m", "-Xmx768m", "-XX:MaxMetaspaceSize=384m", "-Xss4m", "-XX:+UseSerialGC",
            // give memory back after a busy spell, as the app does: with the defaults (70 % free allowed) the heap kept what a search across all
            // extensions had grown it to (298 MB held for 128 MB used). Owner's extensions, 4 searches, idle: 484/462 -> 433/425 MB in memory
            "-XX:MaxHeapFreeRatio=30", "-XX:MinHeapFreeRatio=10",
            "--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-Dcloudstream.worker=true",
            "-XX:ErrorFile=" + File(t, "hs_err_%p.log").absolutePath, "-XX:-CreateCoredumpOnCrash",
            "-Dcloudstream.data=" + d.absolutePath,
            "-Djava.io.tmpdir=" + t.absolutePath, "-Djna.tmpdir=" + t.absolutePath,
            "-Duser.home=" + d.absolutePath,
            "-Djna.boot.library.path=" + nativeDir.absolutePath, "-Djna.nounpack=true",
            "-Dskiko.library.path=" + nativeDir.absolutePath,
            "-Djava.library.path=" + listOf(nativeDir, File(javaHome, "bin")).joinToString(File.pathSeparator) { it.absolutePath },
            *(if (System.getProperty("cloudstream.workerdebug") != null) arrayOf("-Djna.debug_load=true", "-Djna.debug_load.jna=true") else emptyArray()),
            *(if (System.getProperty("cloudstream.workerprobe") != null) arrayOf("-Dcloudstream.workerprobe=1") else emptyArray()),
            // tests: more options for the sandbox's Java (-Dcloudstream.workerjvm=-XX:A,-XX:B), after the ones above so they win
            *(System.getProperty("cloudstream.workerjvm")?.split(',')?.filter { it.isNotBlank() }?.toTypedArray() ?: emptyArray()),
            "-cp", classpath.joinToString(File.pathSeparator),
            "com.lagradost.desktop.isolate.ExtensionWorker",
        )
        // the start-up archive, when the app has made one for this version: read only for the sandbox (it lies outside the sandbox's own folder)
        val cds = WorkerCds.archive(workerRoot, javaHome, classpath)?.takeIf { grantOnce(it.parentFile, false) }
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
        if (cds == null) WorkerCds.trainLater(workerRoot, javaHome, javaExe, classpath, env, ::options)
        else Log.i(TAG, "the sandbox starts with its start-up archive (${cds.name})")
        val child = AppContainerLauncher.launch(container, "\"${javaExe.absolutePath}\" @\"${argFile.absolutePath}\"", data, env, MEMORY_LIMIT, policies)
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
        // cancel any in-flight start so it cannot finish after stop() and leave a sandbox running
        synchronized(this) { starting?.cancel(); starting = null }
        peer?.close("the app stops it")
        process?.destroy()
        peer = null
        ready = null
        process = null
    }

    // ---- the app's settings that extensions read ------------------------------------------------------------------------------------------------

    private val sensitive = Regex("token|secret|password|passwd|credential|cookie|session|pin\\b|auth", RegexOption.IGNORE_CASE)

    /** Sensitive unregistered key heuristic for the app's data store; host-owned namespaces are enforced by [ExtensionKeyRegistry.isAppReserved]. */
    private val appStoreKey = Regex("token|secret|password|passwd|credential|cookie|session|account|\\bpin\\b", RegexOption.IGNORE_CASE)

    private val extensionPrefFileName = Regex("[A-Za-z0-9._-]{1,120}")
    private val hostPrefFiles = setOf("com.lagradost.cloudstream3_preferences", "rebuild_preference")

    private fun isValidExtensionPrefFile(name: String): Boolean =
        extensionPrefFileName.matches(name) &&
            !name.contains("..") &&
            name.lowercase() !in hostPrefFiles

    private fun typed(values: Map<String, *>, keep: (String) -> Boolean): JsonNode {
        val node = mapper.createObjectNode()
        for ((key, value) in values) {
            if (!keep(key)) continue
            val (type, v) = when (value) {
                is String -> "s" to TextNode(value)
                is Int -> "i" to mapper.valueToTree<JsonNode>(value)
                is Long -> "l" to mapper.valueToTree<JsonNode>(value)
                is Float -> "f" to mapper.valueToTree<JsonNode>(value)
                is Boolean -> "b" to mapper.valueToTree<JsonNode>(value)
                is Set<*> -> "set" to mapper.valueToTree<JsonNode>(value.map { it.toString() })
                else -> continue
            }
            node.set<JsonNode>(key, mapper.createObjectNode().put("t", type).also { it.set<JsonNode>("v", v) })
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
        val root = mapper.createObjectNode()
        root.set<JsonNode>("default", typed(androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx).all) {
            ExtensionKeyRegistry.isAllowed(defaultStore, it) || (!it.startsWith("desktop_", ignoreCase = true) && !sensitive.containsMatchIn(it))
        })
        root.set<JsonNode>("store", typed(ctx.getSharedPreferences("rebuild_preference", 0).all) {
            ExtensionKeyRegistry.isAllowed("rebuild_preference", it) || (!ExtensionKeyRegistry.isAppReserved(it) && !appStoreKey.containsMatchIn(it))
        })
        val files = mapper.createObjectNode()
        val appFiles = setOf("com.lagradost.cloudstream3_preferences", "rebuild_preference")
        AndroidRuntime.sharedPrefsDir().listFiles { f -> f.isFile && f.name.endsWith(".xml") }?.forEach { f ->
            val name = f.name.removeSuffix(".xml")
            if (name !in appFiles && Regex("[A-Za-z0-9._-]{1,120}").matches(name)) files.set<JsonNode>(name, typed(ctx.getSharedPreferences(name, 0).all) { true })
        }
        root.set<JsonNode>("files", files)
        root.put("userAgent", runCatching { WebViewResolver.webViewUserAgent ?: com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull())
        return root
    }

    @Volatile private var lastSettingsCheck = 0L
    /** The settings the running sandbox was last sent (null: it has none yet, the next copy is the whole one) */
    @Volatile private var lastSentSettings: JsonNode? = null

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

    private val settingsLock = Mutex()

    /** Tells the sandbox to pick up changed settings (such as a new DNS choice) right away, without waiting for the next poll window */
    fun notifySettingsChanged() {
        lastSettingsCheck = 0L
        settingsHash = 0
        val rpc = rpcOrNull() ?: return
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { runCatching { syncSettings(rpc) } }
    }

    private suspend fun syncSettings(rpc: RpcPeer) {
        // looked at most every second and a half: a call for each piece of a video would otherwise build the snapshot each time
        val now = System.currentTimeMillis()
        if (settingsHash != 0 && now - lastSettingsCheck < 1_500) return
        settingsLock.withLock {
            val t = System.currentTimeMillis()
            if (settingsHash != 0 && t - lastSettingsCheck < 1_500) return
            lastSettingsCheck = t
            val snapshot = settingsSnapshot()
            val hash = snapshot.toString().hashCode()
            if (hash == settingsHash) return
            // only what changed since the last copy, and what was removed: the whole copy each time put back keys the user had cleared and wrote the
            // app's older value over one the extension had changed in the sandbox
            rpc.call("settings", settingsDelta(lastSentSettings, snapshot), 30_000)
            lastSentSettings = snapshot
            settingsHash = hash
        }
    }

    internal fun lastSentSettingsForTest(): JsonNode? = lastSentSettings

    internal fun setLastSentSettingsForTest(snapshot: JsonNode?) {
        lastSentSettings = snapshot
        settingsHash = snapshot?.toString()?.hashCode() ?: 0
        lastSettingsCheck = if (snapshot != null) System.currentTimeMillis() else 0L
    }

    private fun isTypedSpecValid(spec: JsonNode): Boolean {
        val type = spec.get("t")?.asText() ?: return false
        if (type == "rm") return true
        val v = spec.get("v") ?: return false
        if (v.isNull) return false
        return when (type) {
            "s", "i", "l", "f", "b" -> true
            "set" -> v.isArray
            else -> false
        }
    }

    /**
     * Applies a guarded preference delta pushed from the sandboxed worker to host SharedPreferences.
     * Rejects app-reserved keys and pre-existing unregistered host secrets, records allowed keys in
     * [ExtensionKeyRegistry], persists changes, and patches [lastSentSettings] atomically under [settingsLock]
     * so [syncSettings] does not echo worker changes back.
     */
    internal suspend fun applyWorkerPrefsDelta(payload: JsonNode) {
        if (!payload.isObject) return
        settingsLock.withLock {
            val ctx = AndroidRuntime.context
            val defaultStore = androidx.preference.PreferenceManager.getDefaultSharedPreferencesName(ctx)
            val defaultPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            val storePrefs = ctx.getSharedPreferences(ExtensionKeyRegistry.DATA_STORE, 0)

            fun applySection(
                prefs: android.content.SharedPreferences,
                trackedStore: String?,
                section: JsonNode?,
                clearFirst: Boolean,
                allowKey: (String) -> Boolean,
            ): Map<String, JsonNode> {
                val accepted = LinkedHashMap<String, JsonNode>()
                val putKeys = LinkedHashSet<String>()
                val removedKeys = LinkedHashSet<String>()
                val edit = prefs.edit()
                var dirty = false
                if (clearFirst) {
                    edit.clear()
                    dirty = true
                }
                if (section != null && section.isObject) {
                    section.fields().forEach { (key, spec) ->
                        if (!allowKey(key)) {
                            Log.w(TAG, "rejected worker preference write to protected key '$key' in ${trackedStore ?: "extension file"}")
                            return@forEach
                        }
                        if (!isTypedSpecValid(spec)) return@forEach
                        val type = spec.get("t").asText()
                        val v = spec.get("v")
                        when (type) {
                            "s" -> { edit.putString(key, v.asText()); putKeys += key }
                            "i" -> { edit.putInt(key, v.asInt()); putKeys += key }
                            "l" -> { edit.putLong(key, v.asLong()); putKeys += key }
                            "f" -> { edit.putFloat(key, v.floatValue()); putKeys += key }
                            "b" -> { edit.putBoolean(key, v.asBoolean()); putKeys += key }
                            "set" -> { edit.putStringSet(key, v.map { it.asText() }.toSet()); putKeys += key }
                            "rm" -> { edit.remove(key); removedKeys += key }
                            else -> return@forEach
                        }
                        accepted[key] = spec.deepCopy()
                        dirty = true
                    }
                }
                if (dirty) edit.commit()
                if (trackedStore != null && (putKeys.isNotEmpty() || removedKeys.isNotEmpty())) {
                    ExtensionKeyRegistry.recordWorkerKeys(trackedStore, putKeys, removedKeys)
                }
                return accepted
            }

            val acceptedDefault = applySection(
                prefs = defaultPrefs,
                trackedStore = defaultStore,
                section = payload.get("default"),
                clearFirst = false,
            ) { k ->
                !ExtensionKeyRegistry.isAppReserved(k) &&
                    !(sensitive.containsMatchIn(k) && defaultPrefs.contains(k) && !ExtensionKeyRegistry.isAllowed(defaultStore, k))
            }

            val acceptedStore = applySection(
                prefs = storePrefs,
                trackedStore = ExtensionKeyRegistry.DATA_STORE,
                section = payload.get("store"),
                clearFirst = false,
            ) { k ->
                !ExtensionKeyRegistry.isAppReserved(k) &&
                    !(appStoreKey.containsMatchIn(k) && storePrefs.contains(k) && !ExtensionKeyRegistry.isAllowed(ExtensionKeyRegistry.DATA_STORE, k))
            }

            val clearedFiles = LinkedHashSet<String>()
            payload.get("clearedFiles")?.takeIf { it.isArray }?.forEach { node ->
                val name = node.asText()
                if (isValidExtensionPrefFile(name)) clearedFiles += name
                else Log.w(TAG, "rejected worker preference clear for invalid/protected file '$name'")
            }

            val acceptedFiles = LinkedHashMap<String, Map<String, JsonNode>>()
            val fileNodes = payload.get("files")?.takeIf { it.isObject }
            val allFileNames = LinkedHashSet<String>().apply {
                addAll(clearedFiles)
                fileNodes?.fieldNames()?.forEach { name ->
                    if (isValidExtensionPrefFile(name)) add(name)
                    else Log.w(TAG, "rejected worker preference write for invalid/protected file '$name'")
                }
            }
            for (name in allFileNames) {
                val applied = applySection(
                    prefs = ctx.getSharedPreferences(name, 0),
                    trackedStore = null,
                    section = fileNodes?.get(name),
                    clearFirst = name in clearedFiles,
                ) { true }
                acceptedFiles[name] = applied
            }

            // Patch lastSentSettings atomically so the next syncSettings call does not echo worker changes back
            val previous = lastSentSettings
            if (previous is com.fasterxml.jackson.databind.node.ObjectNode) {
                val patched = previous.deepCopy()
                fun patchObject(parent: com.fasterxml.jackson.databind.node.ObjectNode, field: String, updates: Map<String, JsonNode>, clearFirst: Boolean = false) {
                    val obj = (parent.get(field) as? com.fasterxml.jackson.databind.node.ObjectNode)
                        ?: mapper.createObjectNode().also { parent.set<JsonNode>(field, it) }
                    if (clearFirst) obj.removeAll()
                    for ((k, spec) in updates) {
                        if (spec.get("t")?.asText() == "rm") obj.remove(k)
                        else obj.set<JsonNode>(k, spec)
                    }
                }
                if (acceptedDefault.isNotEmpty()) patchObject(patched, "default", acceptedDefault)
                if (acceptedStore.isNotEmpty()) patchObject(patched, "store", acceptedStore)
                if (allFileNames.isNotEmpty()) {
                    val filesObj = (patched.get("files") as? com.fasterxml.jackson.databind.node.ObjectNode)
                        ?: mapper.createObjectNode().also { patched.set<JsonNode>("files", it) }
                    for (name in allFileNames) {
                        patchObject(filesObj, name, acceptedFiles[name].orEmpty(), clearFirst = name in clearedFiles)
                    }
                }
                lastSentSettings = patched
                val current = settingsSnapshot()
                val remaining = settingsDelta(patched, current)
                val noPendingHostDelta =
                    (remaining.get("default")?.size() ?: 0) == 0 &&
                        (remaining.get("store")?.size() ?: 0) == 0 &&
                        (remaining.get("files")?.size() ?: 0) == 0
                if (noPendingHostDelta) {
                    settingsHash = current.toString().hashCode()
                    lastSettingsCheck = System.currentTimeMillis()
                }
            }
        }
    }

    // ---- extensions --------------------------------------------------------------------------------------------------------------------------------

    private fun loadBody(spec: Spec) = mapper.createObjectNode().put("path", spec.path).put("internalName", spec.internalName).put("url", spec.url)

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
        synchronized(loading) { loading += spec.path }
        try {
            return loadPluginNow(spec)
        } finally {
            synchronized(loading) { loading -= spec.path }
        }
    }

    private suspend fun loadPluginNow(spec: Spec): Loaded {
        var attempt = 0
        var reply: JsonNode
        while (true) {
            val rpc = ensureRunning() ?: return Loaded.Unavailable
            // the container may read this file and nothing else of the extension folders
            val container = AppContainerLauncher.container(CONTAINER)
            if (!AppContainerLauncher.hasAccess(container, File(spec.path), false)) AppContainerLauncher.grant(container, File(spec.path), write = false)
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
        val container = AppContainerLauncher.container(CONTAINER)
        if (!AppContainerLauncher.hasAccess(container, File(path), false)) AppContainerLauncher.grant(container, File(path), write = false)
        rpc.call("prepare", mapper.createObjectNode().put("path", path), 120_000)
    }

    suspend fun unloadPlugin(path: String) {
        synchronized(loaded) { loaded.remove(path) }
        synchronized(settingsPaths) { settingsPaths -= path }
        RemoteBrowserHost.closeFor(path)
        val rpc = peer?.takeIf { !it.isClosed } ?: return
        runCatching { rpc.call("unloadPlugin", mapper.createObjectNode().put("path", path), 30_000) }
    }

    /** Sends [op] only when the sandbox process is currently running (used for cleanup like `verifierStop` so a dead sandbox is not restarted). */
    internal suspend fun callIfRunning(op: String, body: Any, timeoutMs: Long): JsonNode? {
        val rpc = peer?.takeIf { !it.isClosed } ?: return null
        return rpc.call(op, body, timeoutMs)
    }

    /** A call for an extension in the sandbox; [onEvent] gets what it sends while the call is open (a link, a subtitle) */
    suspend fun call(op: String, body: Any, timeoutMs: Long, onEvent: ((String, JsonNode) -> Unit)? = null): JsonNode {
        var attempt = 0
        // what the first try already handed over (links, subtitles) would come a second time from a retry: the source list showed them twice
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val events: ((String, JsonNode) -> Unit)? = onEvent?.let { handler -> { op, node -> delivered.set(true); handler(op, node) } }
        while (true) {
            val rpc = ensureRunning() ?: throw IllegalStateException("the extension sandbox is not available")
            try {
                syncCooldowns(rpc)
                syncSettings(rpc)
                return rpc.call(op, body, timeoutMs, events)
            } catch (t: IllegalStateException) {
                // the process ended while it was working (a crash of the Java runtime in it): it is started again, with its extensions, and the request is made once more
                if (attempt++ >= 1 || !rpc.isClosed || delivered.get()) throw t
                Log.w(TAG, "the sandbox ended during $op: starting it again")
            }
        }
    }

    // ---- what the sandbox may ask of the app ------------------------------------------------------------------------------------------------

    private suspend fun serve(req: RpcPeer.Incoming): JsonNode? {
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
            "prefsDelta" -> {
                applyWorkerPrefsDelta(b)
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
                if (declared <= MAX_WEBVIEW_BODY_BYTES) {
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
    private suspend fun webview(req: RpcPeer.Incoming): JsonNode = webview(req.body) { op, body -> req.emit(op, body) }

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
            if (existingClearance.isNotEmpty()) {
                val cookieHeader = runCatching { WebCookies.header(url) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: cookiesForVisitedHosts(setOf(host)).joinToString("; ") { "${it.name}=${it.value}" }
                val probeUa = runCatching { com.lagradost.desktop.runtime.web.WebRuntime.defaultUserAgent }.getOrNull().orEmpty()
                when (probeClearance(request, cookieHeader, probeUa)) {
                    ClearanceProbeResult.ACCEPTED -> {
                        val scopedCookies = cookiesForVisitedHosts(setOf(host))
                        val latestUserAgent = runCatching { WebViewResolver.webViewUserAgent ?: userAgent }.getOrNull()
                        Log.i(TAG, "host already holds valid cf_clearance for $host: skipping WebViewResolver")
                        return mapper.createObjectNode().also { n ->
                            n.putNull("final")
                            n.set<JsonNode>("cookies", mapper.valueToTree(scopedCookies))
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
        val clearanceBefore = if (cloudflareSolve) {
            WebCookies.all().filter { it.name == "cf_clearance" }.associate { it.key to it.value }
        } else emptyMap()
        try {
            return browsers.withPermit {
                // re-validate and pre-resolve off the UI thread right before WebView navigation
                require(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.lagradost.desktop.runtime.web.PrivateNetworkGuard.isAllowed(url) }) { "that address is not allowed" }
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
                            ?.takeIf { it.isNotBlank() }
                            ?: cookiesForVisitedHosts(hostsNow).joinToString("; ") { "${it.name}=${it.value}" }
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
                val cookies = cookiesForVisitedHosts(hostsFinal).distinctBy { it.key }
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
                    n.set<JsonNode>("hosts", mapper.valueToTree(hostsFinal.toList()))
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
