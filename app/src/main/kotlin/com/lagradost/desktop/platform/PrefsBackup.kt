package com.lagradost.desktop.platform

import android.util.Log
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Rolling copies of the app's preference files (`<data>/shared_prefs`: watch history, bookmarks, extension list, settings) in
 * `<data>/backups/prefs-<time>`. Sync extensions (Ultima) mirror a cloud copy onto the local store and delete what the cloud copy
 * lacks, so there is always a recent copy to go back to: taken when the app starts and when the window comes back to the front
 * after 30 minutes; the latest [KEEP] are kept.
 */
object PrefsBackup {
    private const val TAG = "PrefsBackup"
    private const val MIN_GAP_MS = 30 * 60 * 1000L
    private const val KEEP = 12

    private val last = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var lastFingerprint: Map<String, Pair<Long, Long>> = emptyMap()

    fun maybeBackup(reason: String) {
        val now = System.currentTimeMillis()
        val prev = last.get()
        if (now - prev < MIN_GAP_MS) return
        if (!last.compareAndSet(prev, now)) return
        com.lagradost.desktop.core.ioTask { copyNow(reason, now, skipIfUnchanged = true) }
    }

    /** Copies right now, on the calling thread, whatever the gap: before something replaces the data (restoring a backup file) */
    fun snapshotNow(reason: String) {
        val now = System.currentTimeMillis()
        last.set(now)
        copyNow(reason, now, skipIfUnchanged = false)
    }

    private fun containsPluginOrRepoKey(file: File): Boolean = runCatching {
        if (!file.isFile) return false
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.any { "PLUGINS_KEY" in it || "REPOSITORIES_KEY" in it }
        }
    }.getOrDefault(false)

    private fun copyNow(reason: String, now: Long, skipIfUnchanged: Boolean) {
        runCatching {
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                // what is still waiting for its delayed write belongs in the copy
                SharedPreferencesImpl.flushAll()
                val data = AndroidRuntime.dataDir
                val filesByName = LinkedHashMap<String, File>()
                File(data, "shared_prefs")
                    .listFiles { f -> f.isFile && f.name.endsWith(".xml", ignoreCase = true) }
                    ?.forEach { filesByName[it.name.lowercase(Locale.ROOT)] = it }
                File(data, SharedPreferencesImpl.HOST_PREFS_DIR_NAME)
                    .listFiles { f -> f.isFile && f.name.endsWith(".xml", ignoreCase = true) }
                    ?.forEach { filesByName[it.name.lowercase(Locale.ROOT)] = it }
                val files = filesByName.values.toList()
                if (files.isEmpty()) return@Supplier
                val fingerprint = files.associate { it.absolutePath to (it.lastModified() to it.length()) }
                if (skipIfUnchanged && fingerprint == lastFingerprint && lastFingerprint.isNotEmpty()) {
                    return@Supplier
                }
                val root = File(data, "backups").apply { mkdirs() }
                val folder = File(root, "prefs-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now)))
                folder.mkdirs()
                for (f in files) {
                    SharedPreferencesImpl.withFileLock(f) {
                        if (f.isFile) f.copyTo(File(folder, f.name), overwrite = true)
                    }
                }
                lastFingerprint = fingerprint
                // oldest first (the names sort by time)
                // (the newest copy that still has the extension list is never deleted: a sync that empties the store would otherwise push the
                // last good copy out within a few starts: 2026-10-14, a profile tombstone from another device wiped the list)
                val copies = root.listFiles { f -> f.isDirectory && f.name.startsWith("prefs-") }?.sortedBy { it.name }.orEmpty()
                // Scan newest-first so we stop at the first backup containing plugins/repos instead of reading all 12 copies.
                val lastGood = copies.asReversed().firstOrNull { c -> containsPluginOrRepoKey(File(c, "rebuild_preference.xml")) }
                copies.dropLast(KEEP).filter { it != lastGood }.forEach { it.deleteRecursively() }
                Log.i(TAG, "copied ${files.size} preference files to ${folder.name} ($reason)")
                // and the copy outside the data folder that survives an update
                DataKeep.mirror()
            })
        }.onFailure { Log.w(TAG, "backup failed: ${it.message}") }
    }
}
