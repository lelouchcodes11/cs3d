package com.lagradost.desktop.isolate

import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * A start-up archive (class data sharing) for the extension sandbox program: the classes it loads at every start, already parsed and checked. Measured with the
 * packaged app: the program was ready in ~2.7 s without it and ~1.95 s with it, so the extensions load that much sooner after every start.
 *
 * The archive is made by the APP, not by the sandbox: a program of the sandbox could otherwise leave crafted classes behind for its next start. The app runs the
 * program's own start once, outside the sandbox, with a throw-away data folder and no extension (nothing but the app's code runs: it is closed as soon as it says
 * it is ready), and the JVM writes the archive when it ends. The file lies in a folder the sandbox may only read. One archive per version of the app and its
 * runtime (the classes must be the same); an older one is deleted. Only for the packaged app (an archive holds classes from jar files, not from folders).
 */
internal object WorkerCds {
    private const val TAG = "WorkerCds"

    /** Options that keep the JVM's own messages off standard output, which is the sandbox's channel to the app */
    val quietLog = listOf("-Xlog:disable", "-Xlog:all=warning:stderr")

    @Volatile private var training = false

    private val defaultPlaybackActive: () -> Boolean = {
        runCatching { com.lagradost.desktop.player.MpvPlayer.active?.getIsPlaying() == true }.getOrDefault(false)
    }

    internal fun key(
        javaHome: File,
        classpath: List<String>,
        profileKey: String = WorkerResourceBudget.PROFILE_NORMAL,
    ): String {
        val text = profileKey + "|" + javaHome.absolutePath + "|" + System.getProperty("java.version") + "|" + classpath.joinToString(File.pathSeparator)
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }

    fun usable(classpath: List<String>): Boolean = classpath.isNotEmpty() && classpath.all { it.endsWith(".jar", true) } && System.getProperty("cloudstream.workercds") != "off"

    internal fun shouldTrain(
        classpath: List<String>,
        budget: WorkerResourceBudget,
        playbackActive: Boolean,
    ): Boolean = usable(classpath) && budget.allowCdsTraining && !playbackActive

    /** The archive for this app, runtime, and worker profile when it has been made, else null */
    fun archive(
        root: File,
        javaHome: File,
        classpath: List<String>,
        profileKey: String = WorkerResourceBudget.PROFILE_NORMAL,
    ): File? {
        if (!usable(classpath)) return null
        return File(File(root, "cds"), "worker-${key(javaHome, classpath, profileKey)}.jsa").takeIf { it.isFile && it.length() > 0 }
    }

    /**
     * Makes the archive a little after the start when there is none (once per version and worker profile). [args] are the program's options up to its main class,
     * with [trainData] as its data folder; the program is [javaExe] with the small environment [env].
     *
     * Skipped when low-end mode is active ([WorkerResourceBudget.allowCdsTraining] is false) or while media playback is active.
     * @return true if background training was scheduled, false if skipped.
     */
    fun trainLater(
        root: File,
        javaHome: File,
        javaExe: File,
        classpath: List<String>,
        env: Map<String, String>,
        args: (data: File, tmp: File) -> List<String>,
        budget: WorkerResourceBudget = WorkerResourceBudget.current(),
        isPlaybackActive: () -> Boolean = defaultPlaybackActive,
        currentBudget: () -> WorkerResourceBudget = { WorkerResourceBudget.current() },
        delayMs: Long = 90_000L,
        trainAction: (File, File, File, List<String>, Map<String, String>, (File, File) -> List<String>, String) -> Unit = ::train,
    ): Boolean {
        if (!shouldTrain(classpath, budget, isPlaybackActive()) || training || archive(root, javaHome, classpath, budget.profileKey) != null) return false
        training = true
        Thread({
            try {
                // well after the start, when the extensions are loaded and the first pages are drawn
                if (delayMs > 0L) Thread.sleep(delayMs)
                if (!shouldTrain(classpath, currentBudget(), isPlaybackActive())) return@Thread
                trainAction(root, javaHome, javaExe, classpath, env, args, budget.profileKey)
            } catch (t: Throwable) {
                Log.w(TAG, "the start-up archive of the sandbox was not made: $t")
            } finally {
                training = false
            }
        }, "sandbox-cds").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        return true
    }

    private fun train(
        root: File,
        javaHome: File,
        javaExe: File,
        classpath: List<String>,
        env: Map<String, String>,
        args: (data: File, tmp: File) -> List<String>,
        profileKey: String = WorkerResourceBudget.PROFILE_NORMAL,
    ) {
        val dir = File(root, "cds").also { it.mkdirs() }
        val target = File(dir, "worker-${key(javaHome, classpath, profileKey)}.jsa")
        val partial = File(dir, target.name + ".part").also { it.delete() }
        val trainData = File(root, "cds-train").also { it.deleteRecursively(); it.mkdirs() }
        val trainTmp = File(trainData, "tmp").also { it.mkdirs() }
        val started = System.currentTimeMillis()
        val command = listOf(
            javaExe.absolutePath,
            "-XX:ArchiveClassesAtExit=" + partial.absolutePath,
            "-Dcloudstream.workercds.train=true",
        ) + quietLog + args(trainData, trainTmp)
        val pb = ProcessBuilder(command).directory(trainData).redirectOutput(ProcessBuilder.Redirect.DISCARD)
        pb.environment().clear()
        pb.environment().putAll(env + mapOf("TEMP" to trainTmp.absolutePath, "TMP" to trainTmp.absolutePath, "LOCALAPPDATA" to trainData.absolutePath))
        val p = pb.start()
        // low priority: it is work for later starts, the app in use comes first
        runCatching {
            val k = com.sun.jna.platform.win32.Kernel32.INSTANCE
            val h = k.OpenProcess(0x0200 or 0x0400, false, p.pid().toInt()) // PROCESS_SET_INFORMATION | PROCESS_QUERY_INFORMATION
            if (h != null) { k.SetPriorityClass(h, com.sun.jna.platform.win32.WinDef.DWORD(0x00004000)); k.CloseHandle(h) }
        }
        var ready = false
        p.errorStream.bufferedReader().use { r ->
            while (true) {
                val line = r.readLine() ?: break
                if (line.contains("worker: ready")) { ready = true; break }
            }
            // ready: its end (standard input closed) makes it write the archive and exit
            runCatching { p.outputStream.close() }
            r.readText()
        }
        val ended = p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)
        if (!ended) p.destroyForcibly()
        trainData.deleteRecursively()
        if (!ready || !ended || p.exitValue() != 0 || !partial.isFile || partial.length() == 0L) {
            partial.delete()
            Log.w(TAG, "the start-up archive of the sandbox was not made (ready=$ready, ended=$ended)")
            return
        }
        dir.listFiles()?.filter { it.name.startsWith("worker-") && it.name.endsWith(".jsa") && it != target }?.forEach { it.delete() }
        if (!partial.renameTo(target)) { partial.delete(); return }
        Log.i(TAG, "start-up archive of the sandbox made in ${System.currentTimeMillis() - started} ms (${target.length() / (1 shl 20)} MB): the next start of the sandbox is quicker")
    }
}
