package com.lagradost.desktop.runtime

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.CRC32
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * SharedPreferences persisted in the exact XML format Android uses (shared_prefs/<name>.xml),
 * with an append-only delta journal (`<name>.xml.wal`) compacted periodically and on [flushAll],
 * in-memory reads, coalesced asynchronous writes for apply() and synchronous commit().
 *
 * Several processes (the windows of the app started more than once, see MultiInstance) may use the same folder: a write locks only this
 * preference file (`<name>.lock`), tails any newly appended delta records from other processes, and appends only what this process changed
 * to `<name>.xml.wal`. A timer checks the composite disk stamp once a second and tails what another process wrote (the listeners are told
 * which keys changed). What one window saves is therefore seen by the others and nobody's changes are wiped.
 */
class SharedPreferencesImpl(private val file: File) : SharedPreferences {
    private val walFile: File = walFileFor(file)
    private val cachedLockKey: String by lazy { lockKeyFor(file) }

    private val lock = ReentrantReadWriteLock()
    private var map: MutableMap<String, Any?> = HashMap()
    private val listeners = java.util.WeakHashMap<SharedPreferences.OnSharedPreferenceChangeListener, Any>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var loaded = false

    // what this process changed and has not written yet (guarded by `lock`)
    private val pendingPut = HashMap<String, Any>()
    private val pendingDel = HashSet<String>()
    private var pendingClear = false

    // the deletions of the last minutes, for the guard against a bulk wipe
    private val removals = WipeGuard.Window()

    // the file + journal as this process last read or wrote it: another process writing shows as a difference
    @Volatile
    private var diskStamp = NO_DISK
    private var walValidOffset = 0L
    private var walRecords = 0
    private var pendingWrite: ScheduledFuture<*>? = null

    private class Delta(val clear: Boolean, val del: Set<String>, val put: Map<String, Any>)

    private class CommitResult(
        val changed: List<String?>,
        val putKeys: Set<String>,
        val removedKeys: Set<String>,
        val cleared: Boolean,
    )

    private data class FileStamp(val modified: Long, val length: Long)

    private data class DiskStamp(val xml: FileStamp, val wal: FileStamp)

    private data class WalReadResult(val deltas: List<Delta>, val validEndOffset: Long, val recordCount: Int, val stale: Boolean = false)

    private sealed class XmlReadResult {
        object Missing : XmlReadResult()
        class Loaded(val map: MutableMap<String, Any?>) : XmlReadResult()
        class Unreadable(val cause: Throwable) : XmlReadResult()
    }

    companion object {
        private val NO_FILE = FileStamp(0L, -1L)
        private val NO_DISK = DiskStamp(NO_FILE, NO_FILE)
        private val ABSENT = Any()

        private const val WAL_BASE_MAGIC = 0x57414C42 // "WALB" (base XML stamp header: 4B magic + 8B modified + 8B length)
        private const val WAL_BASE_HEADER_BYTES = 20
        private const val WAL_MAGIC = 0x57414C31 // "WAL1"
        private const val WAL_HEADER_BYTES = 12
        private const val WAL_MAX_PAYLOAD_BYTES = 64 * 1024 * 1024
        private const val TYPE_STRING: Byte = 1
        private const val TYPE_BOOLEAN: Byte = 2
        private const val TYPE_INT: Byte = 3
        private const val TYPE_LONG: Byte = 4
        private const val TYPE_FLOAT: Byte = 5
        private const val TYPE_STRING_SET: Byte = 6

        const val SIDECAR_DIR_NAME = "shared_prefs_runtime"
        const val HOST_PREFS_DIR_NAME = "shared_prefs_host"

        private val HOST_STORE_NAMES = setOf(
            "com.lagradost.cloudstream3_preferences",
            "rebuild_preference",
        )

        internal const val COMPACT_MAX_BYTES = 64L * 1024L
        internal const val COMPACT_MAX_RECORDS = 200

        private val writer = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "shared-prefs-writer").also { it.isDaemon = false }
        }
        private val poller = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "shared-prefs-poll").also { it.isDaemon = true }
        }
        private val instances = ArrayList<SharedPreferencesImpl>()

        // per-file in-process lock (FileChannel.lock is per-process, so multiple instances for the same file share one ReentrantLock
        // while unrelated preference files do not block each other)
        private val fileLocks = ConcurrentHashMap<String, ReentrantLock>()

        /**
         * Dynamic poll interval (ms) for cross-process preference refresh. Host sets a calmer cadence
         * when unfocused/minimized so background NTFS `stat()` wakeups drop by up to 93%.
         */
        @Volatile
        @JvmStatic
        var pollIntervalProvider: () -> Long = { 1000L }

        /** Set to false in single-process isolated workers to stop background preference polling completely. */
        @Volatile
        @JvmStatic
        var pollingEnabled: Boolean = true

        /** Global monotonic counter incremented whenever any SharedPreferencesImpl store mutates in memory or from disk. */
        @JvmField
        val globalMutationEpoch = AtomicLong(0L)

        /** Monotonic counter incremented when another process modifies a preference file on disk. */
        @JvmField
        val externalMutationEpoch = AtomicLong(0L)

        init {
            Runtime.getRuntime().addShutdownHook(Thread { flushAll() })
            scheduleNextPoll(1500L)
        }

        private fun scheduleNextPoll(delayMs: Long) {
            if (!pollingEnabled) return
            poller.schedule({
                if (!pollingEnabled) return@schedule
                val list = synchronized(instances) { instances.toList() }
                for (p in list) runCatching { p.refreshFromDisk() }
                if (!pollingEnabled) return@schedule
                val next = runCatching { pollIntervalProvider() }.getOrDefault(1000L).coerceAtLeast(250L)
                scheduleNextPoll(next)
            }, delayMs, TimeUnit.MILLISECONDS)
        }

        /** Write every pending change to disk and compact any pending journal into XML (called on exit and before backups) */
        @JvmStatic
        fun flushAll() {
            val list = synchronized(instances) { instances.toList() }
            for (p in list) p.flushAndCompact()
        }

        /** Called on the caller thread after a commit/apply mutates this store (null in worker process) */
        @Volatile
        @JvmStatic
        var onCommitted: ((store: String, putKeys: Set<String>, removedKeys: Set<String>, cleared: Boolean) -> Unit)? = null

        private fun stampOf(f: File): FileStamp {
            return try {
                val attrs = java.nio.file.Files.readAttributes(
                    f.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,
                )
                if (attrs.isRegularFile) FileStamp(attrs.lastModifiedTime().toMillis(), attrs.size()) else NO_FILE
            } catch (_: Exception) {
                NO_FILE
            }
        }

        private fun walLengthOf(f: File): Long {
            val stamp = stampOf(f)
            return if (stamp == NO_FILE) 0L else stamp.length
        }

        private fun fileLockFor(key: String): ReentrantLock = fileLocks.computeIfAbsent(key) { ReentrantLock() }

        /** True for host-owned preference stores (matched case-insensitively, with or without `.xml`) stored in [HOST_PREFS_DIR_NAME]. */
        @JvmStatic
        fun isHostPreferenceName(name: String): Boolean {
            val lower = name.lowercase(java.util.Locale.ROOT)
            val base = if (lower.endsWith(".xml")) lower.dropLast(4) else lower
            return base in HOST_STORE_NAMES
        }

        /** Dedicated internal runtime directory for `.wal` and `.lock` sidecars, keeping `shared_prefs/` and `shared_prefs_host/` restricted to XML files */
        @JvmStatic
        fun sidecarDirFor(file: File): File {
            val parent = file.parentFile
            return when {
                parent != null &&
                    (parent.name.equals("shared_prefs", ignoreCase = true) ||
                        parent.name.equals(HOST_PREFS_DIR_NAME, ignoreCase = true)) &&
                    parent.parentFile != null ->
                    File(parent.parentFile, SIDECAR_DIR_NAME)
                parent != null -> File(parent, SIDECAR_DIR_NAME)
                else -> File(SIDECAR_DIR_NAME)
            }
        }

        @JvmStatic
        fun walFileFor(file: File): File = File(sidecarDirFor(file), "${file.name}.wal")

        @JvmStatic
        fun lockFileFor(file: File): File = File(sidecarDirFor(file), "${file.nameWithoutExtension}.lock")

        /** Single-pass startup migration covering both legacy sidecars and legacy host preference XML files. */
        @JvmStatic
        fun migrateLegacyLayout(sharedPrefsDir: File, hostPrefsDir: File) {
            if (!sharedPrefsDir.isDirectory) return
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                val entries = sharedPrefsDir.listFiles() ?: return@Supplier
                var hasSidecars = false
                var hasHostLegacy = false
                for (entry in entries) {
                    val name = entry.name
                    if (name.endsWith(".xml.wal", ignoreCase = true) || name.endsWith(".lock", ignoreCase = true)) {
                        hasSidecars = true
                    } else if (
                        (name.endsWith(".xml", ignoreCase = true) && isHostPreferenceName(name)) ||
                        (name.endsWith(".xml.bak", ignoreCase = true) && isHostPreferenceName(name.dropLast(".bak".length))) ||
                        (name.endsWith(".xml.tmp", ignoreCase = true) && isHostPreferenceName(name.dropLast(".tmp".length)))
                    ) {
                        hasHostLegacy = true
                    }
                }
                if (hasSidecars) migrateLegacySidecars(sharedPrefsDir)
                if (hasHostLegacy) migrateLegacyHostPrefs(sharedPrefsDir, hostPrefsDir)
            })
        }

        /**
         * Migrates or cleans up any legacy `.xml.wal` and `.lock` sidecars left inside [sharedPrefsDir] by older versions.
         * Non-empty legacy WALs are moved into the internal runtime sidecar directory when no newer WAL exists there yet.
         */
        @JvmStatic
        fun migrateLegacySidecars(sharedPrefsDir: File) {
            if (!sharedPrefsDir.isDirectory) return
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                val entries = sharedPrefsDir.listFiles() ?: return@Supplier
                for (entry in entries) {
                    if (!entry.isFile) continue
                    val name = entry.name
                    if (name.endsWith(".xml.wal", ignoreCase = true)) {
                        val rawXmlName = name.dropLast(".wal".length)
                        val normalizedXmlName = if (isHostPreferenceName(rawXmlName)) rawXmlName.lowercase(java.util.Locale.ROOT) else rawXmlName
                        val xmlFile = File(sharedPrefsDir, normalizedXmlName)
                        runCatching {
                            withFileLock(xmlFile) {
                                migrateLegacyWalExclusive(xmlFile, entry)
                            }
                        }.onFailure {
                            android.util.Log.w("SharedPreferences", "legacy WAL migration skipped for $name: ${it.message}")
                        }
                    } else if (name.endsWith(".lock", ignoreCase = true)) {
                        runCatching { entry.delete() }
                    }
                }
            })
        }

        private fun migrateLegacyWalExclusive(xmlFile: File, legacyWal: File) {
            if (!legacyWal.isFile) return
            if (legacyWal.length() == 0L) {
                java.nio.file.Files.deleteIfExists(legacyWal.toPath())
                return
            }
            val targetWal = walFileFor(xmlFile)
            check(!targetWal.isFile || targetWal.length() == 0L) {
                "Both preference logs contain data for ${xmlFile.name}"
            }
            java.nio.file.Files.createDirectories(targetWal.parentFile.toPath())
            java.nio.file.Files.move(
                legacyWal.toPath(),
                targetWal.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }

        /**
         * Moves legacy host preference XML files (`com.lagradost.cloudstream3_preferences.xml`, `rebuild_preference.xml`)
         * out of [sharedPrefsDir] into [hostPrefsDir] so `shared_prefs/` contains only extension preference files.
         * If both a legacy file and a migrated file already exist, the [hostPrefsDir] copy is kept and the legacy copy is removed.
         */
        @JvmStatic
        fun migrateLegacyHostPrefs(sharedPrefsDir: File, hostPrefsDir: File) {
            if (!sharedPrefsDir.isDirectory) return
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                val entries = sharedPrefsDir.listFiles() ?: return@Supplier
                for (entry in entries) {
                    if (!entry.isFile) continue
                    val name = entry.name
                    when {
                        name.endsWith(".xml", ignoreCase = true) && isHostPreferenceName(name) -> {
                            runCatching {
                                val targetXml = File(hostPrefsDir, name.lowercase(java.util.Locale.ROOT))
                                withFileLock(targetXml) {
                                    if (!entry.isFile) return@withFileLock
                                    if (targetXml.isFile) {
                                        java.nio.file.Files.deleteIfExists(entry.toPath())
                                    } else {
                                        java.nio.file.Files.createDirectories(hostPrefsDir.toPath())
                                        try {
                                            java.nio.file.Files.move(
                                                entry.toPath(),
                                                targetXml.toPath(),
                                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                                            java.nio.file.Files.move(
                                                entry.toPath(),
                                                targetXml.toPath(),
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        }
                                    }
                                }
                            }.onFailure {
                                android.util.Log.w("SharedPreferences", "host preference migration skipped for $name: ${it.message}")
                            }
                        }
                        name.endsWith(".xml.bak", ignoreCase = true) && isHostPreferenceName(name.dropLast(".bak".length)) -> {
                            runCatching {
                                val xmlName = name.dropLast(".bak".length).lowercase(java.util.Locale.ROOT)
                                val targetXml = File(hostPrefsDir, xmlName)
                                withFileLock(targetXml) {
                                    if (!entry.isFile) return@withFileLock
                                    if (targetXml.isFile || File(sharedPrefsDir, name.dropLast(".bak".length)).isFile) {
                                        java.nio.file.Files.deleteIfExists(entry.toPath())
                                    } else {
                                        java.nio.file.Files.createDirectories(hostPrefsDir.toPath())
                                        val targetBak = File(hostPrefsDir, "$xmlName.bak")
                                        try {
                                            java.nio.file.Files.move(
                                                entry.toPath(),
                                                targetBak.toPath(),
                                                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                                            java.nio.file.Files.move(
                                                entry.toPath(),
                                                targetBak.toPath(),
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                                            )
                                        }
                                    }
                                }
                            }.onFailure {
                                android.util.Log.w("SharedPreferences", "host preference backup migration skipped for $name: ${it.message}")
                            }
                        }
                        name.endsWith(".xml.tmp", ignoreCase = true) && isHostPreferenceName(name.dropLast(".tmp".length)) -> {
                            runCatching { java.nio.file.Files.deleteIfExists(entry.toPath()) }
                        }
                    }
                }
            })
        }

        private fun lockKeyFor(file: File): String =
            runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

        /** Runs [block] with [file]'s per-file lock held across threads and processes (when the OS lock cannot be had it runs with the in-process lock) */
        fun <T> withFileLock(file: File, block: () -> T): T = withFileLock(file, lockKeyFor(file), block)

        internal fun <T> withFileLock(file: File, lockKey: String, block: () -> T): T = com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            val processFileLock = fileLockFor(lockKey)
            processFileLock.lock()
            var channel: FileChannel? = null
            var held: java.nio.channels.FileLock? = null
            try {
                try {
                    val lockFile = lockFileFor(file)
                    lockFile.parentFile?.mkdirs()
                    channel = FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                    held = channel.lock()
                } catch (_: Throwable) {
                }
                block()
            } finally {
                runCatching { held?.release() }
                runCatching { channel?.close() }
                processFileLock.unlock()
            }
        })
    }

    init {
        synchronized(instances) { instances.add(this) }
    }

    internal fun closeAndUnregister() {
        synchronized(this) {
            pendingWrite?.cancel(false)
            pendingWrite = null
        }
        synchronized(instances) { instances.remove(this) }
    }

    private fun currentDiskStamp(): DiskStamp = com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
        DiskStamp(stampOf(file), stampOf(walFile))
    })

    /** Runs [block] with this preference file's per-file lock held across threads and processes (when the OS lock cannot be had it runs with the in-process lock) */
    private fun <T> exclusive(block: () -> T): T = withFileLock(file, cachedLockKey, block)

    /** True when `<name>.xml` was modified externally after the last WAL was created (checked via WAL base-XML stamp when present, falling back to mtime for legacy WALs) */
    private fun isWalStaleExclusive(): Boolean {
        if (!walFile.isFile) return false
        val len = walFile.length()
        if (len <= 0L) return false
        val xmlStamp = stampOf(file)
        if (len >= WAL_BASE_HEADER_BYTES) {
            val baseHeader = readWalBaseHeader()
            if (baseHeader != null) return baseHeader != xmlStamp
        }
        return file.isFile && file.lastModified() > walFile.lastModified()
    }

    private fun readWalBaseHeader(): FileStamp? {
        return try {
            FileChannel.open(walFile.toPath(), StandardOpenOption.READ).use { ch ->
                val buf = ByteBuffer.allocate(WAL_BASE_HEADER_BYTES)
                if (!readFully(ch, buf)) return null
                buf.flip()
                if (buf.int != WAL_BASE_MAGIC) return null
                FileStamp(buf.long, buf.long)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        loadOnce()
    }

    // Several startup threads can request the same store before the first XML and WAL read finishes.
    @Synchronized
    private fun loadOnce() {
        if (loaded) return
        data class LoadState(
            val map: MutableMap<String, Any?>,
            val stamp: DiskStamp,
            val validOffset: Long,
            val records: Int,
        )
        val state = exclusive {
            val legacyWal = File(file.path + ".wal")
            if (legacyWal.isFile && legacyWal != walFile) {
                migrateLegacyWalExclusive(file, legacyWal)
            }
            val legacyLock = file.parentFile?.let { File(it, "${file.nameWithoutExtension}.lock") }
            if (legacyLock != null && legacyLock.isFile && legacyLock != lockFileFor(file)) {
                runCatching { legacyLock.delete() }
            }
            val loadedMap = load()
            val xmlStamp = stampOf(file)
            val walStamp = stampOf(walFile)
            val rawWalLen = walLengthOf(walFile)
            if (rawWalLen > 0L && !isWalStaleExclusive()) {
                val wal = readWalFrom(0L)
                if (!wal.stale) {
                    for (d in wal.deltas) applyDelta(loadedMap, d.clear, d.del, d.put)
                    LoadState(loadedMap, DiskStamp(xmlStamp, walStamp), wal.validEndOffset, wal.recordCount)
                } else {
                    LoadState(loadedMap, DiskStamp(xmlStamp, walStamp), 0L, 0)
                }
            } else {
                LoadState(loadedMap, DiskStamp(xmlStamp, walStamp), 0L, 0)
            }
        }
        lock.write {
            if (loaded) return
            map = state.map
            diskStamp = state.stamp
            walValidOffset = state.validOffset
            walRecords = state.records
            loaded = true
        }
    }

    /** A `.bak` is what older versions left when they were stopped while writing: it is only worth something when the file itself is gone */
    private fun settleOldBackup() {
        val backup = File(file.path + ".bak")
        if (!backup.exists()) return
        if (!file.exists()) backup.renameTo(file) else backup.delete()
    }

    private fun load(): MutableMap<String, Any?> {
        settleOldBackup()
        if (!file.exists()) return HashMap()
        return try {
            FileInputStream(file).use { stream -> parse(stream) }
        } catch (t: Throwable) {
            android.util.Log.e("SharedPreferences", "Failed to read ${file.name}: ${t.message}")
            // Keep the unreadable file, it would otherwise be overwritten by the next commit
            try {
                file.copyTo(File(file.path + ".corrupt-" + System.currentTimeMillis()), overwrite = false)
            } catch (_: Throwable) {
            }
            HashMap()
        }
    }

    /** Reads the file as it is now without modifying it (distinguishing missing from unreadable) */
    private fun readIfReadable(): XmlReadResult {
        settleOldBackup()
        if (!file.exists()) return XmlReadResult.Missing
        return try {
            XmlReadResult.Loaded(FileInputStream(file).use { stream -> parse(stream) })
        } catch (t: Throwable) {
            XmlReadResult.Unreadable(t)
        }
    }

    private fun parse(stream: java.io.InputStream): MutableMap<String, Any?> {
        // tolerate a UTF-8 BOM (e.g. a preference file edited with Notepad/PowerShell) instead of failing XML parse and discarding preferences
        val buffered = java.io.PushbackInputStream(stream, 3)
        val bom = ByteArray(3)
        val n = buffered.read(bom)
        if (n > 0 && !(n == 3 && bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte())) {
            buffered.unread(bom, 0, n)
        }
        val parser = android.util.Xml.newPullParser()
        parser.setInput(buffered, "UTF-8")
        val result = HashMap<String, Any?>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.depth == 2) {
                val tag = parser.name
                val name = parser.getAttributeValue(null, "name")
                when (tag) {
                    "string" -> result[name] = parser.nextText()
                    "boolean" -> result[name] = parser.getAttributeValue(null, "value").toBoolean()
                    "int" -> result[name] = parser.getAttributeValue(null, "value").toInt()
                    "long" -> result[name] = parser.getAttributeValue(null, "value").toLong()
                    "float" -> result[name] = parser.getAttributeValue(null, "value").toFloat()
                    "null" -> result[name] = null
                    "set" -> {
                        val set = HashSet<String>()
                        val depth = parser.depth
                        while (true) {
                            val e = parser.next()
                            if (e == XmlPullParser.END_TAG && parser.depth == depth) break
                            if (e == XmlPullParser.START_TAG && parser.name == "string") set.add(parser.nextText())
                            if (e == XmlPullParser.END_DOCUMENT) break
                        }
                        result[name] = set
                    }
                }
            }
            event = parser.next()
        }
        return result
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> {
                    if (c.code < 0x20 && c != '\n' && c != '\t' && c != '\r') sb.append("&#").append(c.code).append(';')
                    else if (c == '\r') sb.append("&#13;")
                    else sb.append(c)
                }
            }
        }
        return sb.toString()
    }

    private fun writeXmlTo(snapshot: Map<String, Any?>, out: java.io.OutputStream) {
        val w = java.io.BufferedWriter(java.io.OutputStreamWriter(out, Charsets.UTF_8), 16 * 1024)
        w.append("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n")
        for (key in snapshot.keys.sorted()) {
            val v = snapshot[key]
            val n = escape(key)
            when (v) {
                null -> w.append("    <null name=\"").append(n).append("\" />\n")
                is String -> w.append("    <string name=\"").append(n).append("\">").append(escape(v)).append("</string>\n")
                is Boolean -> w.append("    <boolean name=\"").append(n).append("\" value=\"").append(v.toString()).append("\" />\n")
                is Int -> w.append("    <int name=\"").append(n).append("\" value=\"").append(v.toString()).append("\" />\n")
                is Long -> w.append("    <long name=\"").append(n).append("\" value=\"").append(v.toString()).append("\" />\n")
                is Float -> w.append("    <float name=\"").append(n).append("\" value=\"").append(v.toString()).append("\" />\n")
                is Set<*> -> {
                    w.append("    <set name=\"").append(n).append("\">\n")
                    for (s in v) w.append("        <string>").append(escape(s.toString())).append("</string>\n")
                    w.append("    </set>\n")
                }
                else -> w.append("    <string name=\"").append(n).append("\">").append(escape(v.toString())).append("</string>\n")
            }
        }
        w.append("</map>\n")
        w.flush()
    }

    private fun writeFile(snapshot: Map<String, Any?>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            writeXmlTo(snapshot, out)
            out.flush()
            runCatching { out.fd.sync() }
        }
        // The file is never missing, not even for an instant. It used to be renamed away and the new one renamed in; a sync extension (Ultima)
        // that listed shared_prefs in between found no profile `rebuild_preference`, took it for deleted, recorded a tombstone and wiped the
        // extension list, the accounts and the library here and on the phone. Replacing is one step (or, when Windows refuses it because
        // another program has the file open, an overwrite in place).
        try {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            java.io.FileOutputStream(file).use { out ->
                writeXmlTo(snapshot, out)
                out.flush()
                runCatching { out.fd.sync() }
            }
            tmp.delete()
        }
    }

    private fun writeUtf8String(out: DataOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readUtf8String(input: DataInputStream, remainingLimit: Int): String {
        val len = input.readInt()
        if (len < 0 || len > remainingLimit) throw EOFException("Invalid string length: $len")
        val bytes = ByteArray(len)
        input.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun encodeWalRecord(delta: Delta): ByteArray {
        val payloadOut = ByteArrayOutputStream(128)
        DataOutputStream(payloadOut).use { out ->
            out.writeByte(if (delta.clear) 1 else 0)
            out.writeInt(delta.del.size)
            for (k in delta.del) writeUtf8String(out, k)
            out.writeInt(delta.put.size)
            for ((k, v) in delta.put) {
                writeUtf8String(out, k)
                when (v) {
                    is String -> {
                        out.writeByte(TYPE_STRING.toInt())
                        writeUtf8String(out, v)
                    }
                    is Boolean -> {
                        out.writeByte(TYPE_BOOLEAN.toInt())
                        out.writeBoolean(v)
                    }
                    is Int -> {
                        out.writeByte(TYPE_INT.toInt())
                        out.writeInt(v)
                    }
                    is Long -> {
                        out.writeByte(TYPE_LONG.toInt())
                        out.writeLong(v)
                    }
                    is Float -> {
                        out.writeByte(TYPE_FLOAT.toInt())
                        out.writeInt(java.lang.Float.floatToRawIntBits(v))
                    }
                    is Set<*> -> {
                        out.writeByte(TYPE_STRING_SET.toInt())
                        out.writeInt(v.size)
                        for (s in v) writeUtf8String(out, s.toString())
                    }
                    else -> {
                        out.writeByte(TYPE_STRING.toInt())
                        writeUtf8String(out, v.toString())
                    }
                }
            }
        }
        val payload = payloadOut.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        val buf = ByteBuffer.allocate(WAL_HEADER_BYTES + payload.size)
        buf.putInt(WAL_MAGIC)
        buf.putInt(payload.size)
        buf.putInt(crc)
        buf.put(payload)
        return buf.array()
    }

    private fun decodeWalPayload(payload: ByteArray): Delta {
        val input = DataInputStream(ByteArrayInputStream(payload))
        val limit = payload.size
        val flags = input.readByte().toInt()
        val clear = (flags and 1) != 0
        val delCount = input.readInt()
        if (delCount < 0 || delCount > limit) throw EOFException("Invalid delCount: $delCount")
        val del = HashSet<String>(delCount)
        for (i in 0 until delCount) del.add(readUtf8String(input, limit))
        val putCount = input.readInt()
        if (putCount < 0 || putCount > limit) throw EOFException("Invalid putCount: $putCount")
        val put = HashMap<String, Any>(putCount)
        for (i in 0 until putCount) {
            val k = readUtf8String(input, limit)
            val v: Any = when (input.readByte()) {
                TYPE_STRING -> readUtf8String(input, limit)
                TYPE_BOOLEAN -> input.readBoolean()
                TYPE_INT -> input.readInt()
                TYPE_LONG -> input.readLong()
                TYPE_FLOAT -> java.lang.Float.intBitsToFloat(input.readInt())
                TYPE_STRING_SET -> {
                    val size = input.readInt()
                    if (size < 0 || size > limit) throw EOFException("Invalid set size: $size")
                    val set = HashSet<String>(size)
                    for (j in 0 until size) set.add(readUtf8String(input, limit))
                    set
                }
                else -> throw EOFException("Unknown WAL value type")
            }
            put[k] = v
        }
        if (input.available() != 0) throw EOFException("Trailing bytes in WAL payload")
        return Delta(clear, del, put)
    }

    /** Reads valid length-framed, CRC32-verified WAL records starting at [startOffset], stopping cleanly before any incomplete/corrupt tail */
    private fun readWalFrom(startOffset: Long): WalReadResult {
        if (!walFile.isFile) return WalReadResult(emptyList(), startOffset, 0)
        val fileLen = walFile.length()
        if (startOffset < 0L || startOffset >= fileLen) return WalReadResult(emptyList(), startOffset.coerceAtLeast(0L), 0)
        val deltas = ArrayList<Delta>()
        var offset = startOffset
        var count = 0
        try {
            FileChannel.open(walFile.toPath(), StandardOpenOption.READ).use { ch ->
                ch.position(startOffset)
                if (startOffset == 0L && fileLen >= WAL_BASE_HEADER_BYTES) {
                    val baseBuf = ByteBuffer.allocate(WAL_BASE_HEADER_BYTES)
                    if (readFully(ch, baseBuf)) {
                        baseBuf.flip()
                        val magic = baseBuf.int
                        if (magic == WAL_BASE_MAGIC) {
                            val baseXml = FileStamp(baseBuf.long, baseBuf.long)
                            if (baseXml != stampOf(file)) {
                                return WalReadResult(emptyList(), 0L, 0, stale = true)
                            }
                            offset = WAL_BASE_HEADER_BYTES.toLong()
                        } else {
                            ch.position(0L)
                        }
                    } else {
                        ch.position(0L)
                    }
                }
                val headerBuf = ByteBuffer.allocate(WAL_HEADER_BYTES)
                while (offset + WAL_HEADER_BYTES <= fileLen) {
                    headerBuf.clear()
                    if (!readFully(ch, headerBuf)) break
                    headerBuf.flip()
                    val magic = headerBuf.int
                    val payloadLen = headerBuf.int
                    val expectedCrc = headerBuf.int
                    if (magic != WAL_MAGIC || payloadLen < 0 || payloadLen > WAL_MAX_PAYLOAD_BYTES) break
                    val recordEnd = offset + WAL_HEADER_BYTES + payloadLen.toLong()
                    if (recordEnd > fileLen) break
                    val payload = ByteArray(payloadLen)
                    if (!readFully(ch, ByteBuffer.wrap(payload))) break
                    val actualCrc = CRC32().apply { update(payload) }.value.toInt()
                    if (actualCrc != expectedCrc) break
                    val delta = try {
                        decodeWalPayload(payload)
                    } catch (_: Throwable) {
                        break
                    }
                    deltas.add(delta)
                    offset = recordEnd
                    count++
                }
            }
        } catch (_: Throwable) {
        }
        return WalReadResult(deltas, offset, count)
    }

    private fun readFully(ch: FileChannel, buf: ByteBuffer): Boolean {
        while (buf.hasRemaining()) {
            val n = ch.read(buf)
            if (n < 0) return false
        }
        return true
    }

    private fun appendWalRecord(record: ByteArray, atOffset: Long, baseXml: FileStamp): Long {
        walFile.parentFile?.mkdirs()
        var writtenEnd = atOffset
        FileChannel.open(walFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
            if (ch.size() > atOffset) ch.truncate(atOffset)
            ch.position(atOffset)
            if (atOffset == 0L) {
                val baseBuf = ByteBuffer.allocate(WAL_BASE_HEADER_BYTES)
                baseBuf.putInt(WAL_BASE_MAGIC)
                baseBuf.putLong(baseXml.modified)
                baseBuf.putLong(baseXml.length)
                baseBuf.flip()
                while (baseBuf.hasRemaining()) ch.write(baseBuf)
                writtenEnd += WAL_BASE_HEADER_BYTES.toLong()
            }
            val buf = ByteBuffer.wrap(record)
            while (buf.hasRemaining()) ch.write(buf)
            writtenEnd += record.size.toLong()
        }
        return writtenEnd
    }

    private fun truncateWal() {
        if (!walFile.isFile) return
        try {
            FileChannel.open(walFile.toPath(), StandardOpenOption.WRITE).use { ch -> ch.truncate(0L) }
        } catch (_: Throwable) {
            runCatching { walFile.delete() }
        }
    }

    private fun applyDelta(target: MutableMap<String, Any?>, clear: Boolean, del: Set<String>, put: Map<String, Any>) {
        if (clear) target.clear()
        for (k in del) target.remove(k)
        target.putAll(put)
    }

    /** The keys whose value differs between the two maps */
    private fun differing(old: Map<String, Any?>, new: Map<String, Any?>): List<String?> {
        val keys = HashSet<String>(old.keys).also { it.addAll(new.keys) }
        return keys.filter { old.containsKey(it) != new.containsKey(it) || old[it] != new[it] }
    }

    /** Applies deltas read from another process onto [map] while keeping [ownDelta] and uncommitted pending edits on top */
    private fun mergeExternalDeltas(theirsDeltas: List<Delta>, ownDelta: Delta?): List<String?> {
        if (theirsDeltas.isEmpty()) return emptyList()
        return lock.write {
            val hasClear = theirsDeltas.any { it.clear }
            if (hasClear) {
                val before = HashMap(map)
                for (d in theirsDeltas) applyDelta(map, d.clear, d.del, d.put)
                if (ownDelta != null) applyDelta(map, ownDelta.clear, ownDelta.del, ownDelta.put)
                applyDelta(map, pendingClear, pendingDel, pendingPut)
                differing(before, map)
            } else {
                val touched = HashSet<String>()
                for (d in theirsDeltas) {
                    touched.addAll(d.del)
                    touched.addAll(d.put.keys)
                }
                val before = HashMap<String, Any?>(touched.size)
                for (k in touched) before[k] = if (map.containsKey(k)) map[k] else ABSENT
                for (d in theirsDeltas) applyDelta(map, false, d.del, d.put)
                if (ownDelta != null) applyDelta(map, ownDelta.clear, ownDelta.del, ownDelta.put)
                applyDelta(map, pendingClear, pendingDel, pendingPut)
                touched.filter { k ->
                    val after = if (map.containsKey(k)) map[k] else ABSENT
                    before[k] != after
                }
            }
        }
    }

    /**
     * Synchronizes in-memory state with any disk changes written by another process or external XML edit.
     * Must be called inside [exclusive].
     */
    private fun syncFromDiskExclusive(ownDelta: Delta?): List<String?> {
        val currentXml = stampOf(file)
        val currentWal = stampOf(walFile)
        val currentWalLen = walLengthOf(walFile)
        val currentStamp = DiskStamp(currentXml, currentWal)
        if (currentStamp == diskStamp) return emptyList()

        // Only tail when XML is unchanged, previous WAL had no skipped corrupt tail, WAL grew monotonically, and WAL is not stale
        val prevWalLen = if (diskStamp.wal.length < 0L) 0L else diskStamp.wal.length
        val canTail = currentXml == diskStamp.xml &&
            walValidOffset == prevWalLen &&
            currentWalLen >= walValidOffset &&
            !isWalStaleExclusive()
        if (canTail) {
            val wal = readWalFrom(walValidOffset)
            if (!wal.stale) {
                val changed = mergeExternalDeltas(wal.deltas, ownDelta)
                if (changed.isNotEmpty()) globalMutationEpoch.incrementAndGet()
                walValidOffset = wal.validEndOffset
                walRecords += wal.recordCount
                diskStamp = currentStamp
                return changed
            }
        }

        // Full reload: another process compacted, the WAL shrank/had a corrupt tail, or the XML file was edited externally
        val baseResult = readIfReadable()
        if (baseResult is XmlReadResult.Unreadable) {
            throw IOException("Failed to read ${file.name} during full reload", baseResult.cause)
        }
        val staleWal = isWalStaleExclusive()
        val wal = if (!staleWal && currentWalLen > 0L) readWalFrom(0L) else WalReadResult(emptyList(), 0L, 0, stale = staleWal)
        val base = when (baseResult) {
            is XmlReadResult.Loaded -> baseResult.map
            is XmlReadResult.Missing -> {
                if (wal.deltas.isNotEmpty()) {
                    throw IOException("Base XML ${file.name} is missing while WAL contains ${wal.deltas.size} delta(s)")
                }
                null
            }
            is XmlReadResult.Unreadable -> throw IOException("Failed to read ${file.name} during full reload", baseResult.cause)
        }
        val changed = if (base != null) {
            lock.write {
                val merged: MutableMap<String, Any?> = HashMap(base)
                for (d in wal.deltas) applyDelta(merged, d.clear, d.del, d.put)
                if (ownDelta != null) applyDelta(merged, ownDelta.clear, ownDelta.del, ownDelta.put)
                applyDelta(merged, pendingClear, pendingDel, pendingPut)
                val diff = differing(map, merged)
                map = merged
                diff
            }
        } else {
            emptyList()
        }
        if (changed.isNotEmpty()) globalMutationEpoch.incrementAndGet()
        walValidOffset = wal.validEndOffset
        walRecords = wal.recordCount
        diskStamp = currentStamp
        return changed
    }

    private fun compactExclusive() {
        val snapshot = lock.read { HashMap(map) }
        writeFile(snapshot)
        truncateWal()
        walValidOffset = 0L
        walRecords = 0
        diskStamp = DiskStamp(stampOf(file), stampOf(walFile))
    }

    @Synchronized
    private fun writeToDiskIfDirty() {
        val delta = lock.write {
            if (pendingPut.isEmpty() && pendingDel.isEmpty() && !pendingClear) null
            else Delta(pendingClear, HashSet(pendingDel), HashMap(pendingPut)).also {
                pendingPut.clear()
                pendingDel.clear()
                pendingClear = false
            }
        } ?: return
        var written = false
        var changedByOthers: List<String?> = emptyList()
        try {
            exclusive {
                file.parentFile?.mkdirs()
                changedByOthers = syncFromDiskExclusive(delta)
                val staleWal = isWalStaleExclusive()
                val encoded = if (delta.clear || !file.exists() || staleWal) null else encodeWalRecord(delta)
                val headerExtra = if (walValidOffset == 0L) WAL_BASE_HEADER_BYTES.toLong() else 0L
                val shouldCompact = encoded == null ||
                    walValidOffset + headerExtra + encoded.size.toLong() >= COMPACT_MAX_BYTES ||
                    walRecords + 1 >= COMPACT_MAX_RECORDS
                if (shouldCompact) {
                    compactExclusive()
                } else {
                    val xmlStamp = stampOf(file)
                    val newOffset = appendWalRecord(encoded, walValidOffset, xmlStamp)
                    walValidOffset = newOffset
                    walRecords += 1
                    diskStamp = DiskStamp(xmlStamp, stampOf(walFile))
                }
                written = true
            }
        } catch (t: Throwable) {
            android.util.Log.e("SharedPreferences", "Failed to write ${file.name}: ${t.message}")
        }
        if (!written) {
            // keep the changes for the next try
            lock.write {
                if (delta.clear) pendingClear = true
                for ((k, v) in delta.put) if (!pendingDel.contains(k) && !pendingPut.containsKey(k)) pendingPut[k] = v
                for (k in delta.del) if (!pendingPut.containsKey(k)) pendingDel.add(k)
            }
        }
        if (changedByOthers.isNotEmpty()) externalMutationEpoch.incrementAndGet()
        notifyListeners(changedByOthers)
    }

    /** Flushes any pending in-memory edits and compacts any non-empty WAL into `<name>.xml` */
    @Synchronized
    internal fun flushAndCompact() {
        pendingWrite?.cancel(false)
        pendingWrite = null
        val hasPending = lock.read { pendingPut.isNotEmpty() || pendingDel.isNotEmpty() || pendingClear }
        val hasWal = com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier { walLengthOf(walFile) > 0L })
        if (!hasPending && !hasWal) return
        if (!loaded) ensureLoaded()
        val delta = lock.write {
            if (pendingPut.isEmpty() && pendingDel.isEmpty() && !pendingClear) null
            else Delta(pendingClear, HashSet(pendingDel), HashMap(pendingPut)).also {
                pendingPut.clear()
                pendingDel.clear()
                pendingClear = false
            }
        }
        var written = false
        var changedByOthers: List<String?> = emptyList()
        try {
            exclusive {
                file.parentFile?.mkdirs()
                changedByOthers = syncFromDiskExclusive(delta)
                if (delta != null || walLengthOf(walFile) > 0L) {
                    compactExclusive()
                }
                written = true
            }
        } catch (t: Throwable) {
            android.util.Log.e("SharedPreferences", "Failed to flush ${file.name}: ${t.message}")
        }
        if (!written && delta != null) {
            lock.write {
                if (delta.clear) pendingClear = true
                for ((k, v) in delta.put) if (!pendingDel.contains(k) && !pendingPut.containsKey(k)) pendingPut[k] = v
                for (k in delta.del) if (!pendingPut.containsKey(k)) pendingDel.add(k)
            }
        }
        if (changedByOthers.isNotEmpty()) externalMutationEpoch.incrementAndGet()
        notifyListeners(changedByOthers)
    }

    /** Takes over what another process wrote to the file or journal (the timer calls this every second) */
    internal fun refreshFromDisk() {
        if (!loaded || currentDiskStamp() == diskStamp) return
        var changed: List<String?> = emptyList()
        try {
            synchronized(this) {
                exclusive {
                    if (currentDiskStamp() == diskStamp) return@exclusive
                    changed = syncFromDiskExclusive(null)
                }
            }
        } catch (e: IOException) {
            android.util.Log.w("SharedPreferences", "Failed to refresh ${file.name}: ${e.message}")
            return
        }
        if (changed.isNotEmpty()) externalMutationEpoch.incrementAndGet()
        notifyListeners(changed)
    }

    private fun scheduleWrite() {
        synchronized(this) {
            pendingWrite?.cancel(false)
            pendingWrite = writer.schedule({ writeToDiskIfDirty() }, 250, TimeUnit.MILLISECONDS)
        }
    }

    /** Return a detached list without copying unrelated values or exposing the live key set. */
    fun keysStartingWith(prefix: String): List<String> {
        ensureLoaded()
        return lock.read { map.keys.filter { it.startsWith(prefix) } }
    }

    /** Sample one saved record without building a list of every matching key. */
    fun firstKeyStartingWith(prefix: String): String? {
        ensureLoaded()
        return lock.read { map.keys.firstOrNull { it.startsWith(prefix) } }
    }

    /** Return all non-null String values whose keys start with [prefix] in a single read-lock pass. */
    fun stringValuesStartingWith(prefix: String): List<String> {
        ensureLoaded()
        return lock.read {
            val out = ArrayList<String>()
            for ((k, v) in map) {
                if (k.startsWith(prefix) && v is String) out.add(v)
            }
            out
        }
    }

    override fun getAll(): Map<String, *> {
        ensureLoaded()
        return lock.read { HashMap(map) }
    }

    override fun getString(key: String?, defValue: String?): String? {
        ensureLoaded()
        return lock.read { (map[key] as? String) ?: defValue }
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: Set<String>?): Set<String>? {
        ensureLoaded()
        return lock.read { (map[key] as? Set<String>)?.let { HashSet(it) } ?: defValues }
    }

    private inline fun <reified T> typed(key: String?, def: T): T {
        ensureLoaded()
        return lock.read {
            val v = map[key]
            if (v == null) def
            else if (v is T) v
            else throw ClassCastException("${v.javaClass.name} cannot be cast to ${T::class.java.name}")
        }
    }

    override fun getInt(key: String?, defValue: Int): Int = typed(key, defValue)
    override fun getLong(key: String?, defValue: Long): Long = typed(key, defValue)
    override fun getFloat(key: String?, defValue: Float): Float = typed(key, defValue)
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = typed(key, defValue)

    override fun contains(key: String?): Boolean {
        ensureLoaded()
        return lock.read { map.containsKey(key) }
    }

    override fun edit(): SharedPreferences.Editor = EditorImpl()

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners[listener] = Any() }
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    private fun notifyListeners(keys: List<String?>) {
        if (keys.isEmpty()) return
        val ls = synchronized(listeners) { listeners.keys.toList() }
        if (ls.isEmpty()) return
        val run = Runnable {
            for (k in keys.asReversed()) for (l in ls) l.onSharedPreferenceChanged(this, k)
        }
        if (Looper.getMainLooper().isCurrentThread) run.run() else mainHandler.post(run)
    }

    private inner class EditorImpl : SharedPreferences.Editor {
        private val modified = LinkedHashMap<String, Any?>()
        private val removed = HashSet<String>()
        private var clear = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor = synchronized(this) {
            modified[key] = value; removed.remove(key); this
        }

        override fun putStringSet(key: String, values: Set<String>?): SharedPreferences.Editor = synchronized(this) {
            modified[key] = values?.let { HashSet(it) }; removed.remove(key); this
        }

        override fun putInt(key: String, value: Int): SharedPreferences.Editor = synchronized(this) {
            modified[key] = value; removed.remove(key); this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor = synchronized(this) {
            modified[key] = value; removed.remove(key); this
        }

        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = synchronized(this) {
            modified[key] = value; removed.remove(key); this
        }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = synchronized(this) {
            modified[key] = value; removed.remove(key); this
        }

        override fun remove(key: String): SharedPreferences.Editor = synchronized(this) {
            modified.remove(key); removed.add(key); this
        }

        override fun clear(): SharedPreferences.Editor = synchronized(this) {
            clear = true; this
        }

        private fun commitToMemory(trackHook: Boolean): CommitResult {
            ensureLoaded()
            val changed = ArrayList<String?>()
            val putKeys = if (trackHook) HashSet<String>() else null
            val removedKeys = if (trackHook) HashSet<String>() else null
            var wasCleared = false
            var kept = 0
            // which keys were kept (named in the log: "1 of your saved items" alone did not say what a sync extension went after)
            val keptKeys = ArrayList<String>()
            var total = 0
            lock.write {
                synchronized(this) {
                    // what this change would take away; the guard (WipeGuard) holds back a bulk deletion that is not the user's own
                    var keep: Set<String> = emptySet()
                    var restore: Map<String, Any?> = emptyMap()
                    if (WipeGuard.enabled && !WipeGuard.allowed()) {
                        val wouldRemove = HashSet<String>()
                        if (clear) wouldRemove.addAll(map.keys)
                        for (k in removed) if (map.containsKey(k)) wouldRemove.add(k)
                        for ((k, v) in modified) if (v == null && map.containsKey(k)) wouldRemove.add(k)
                        // a key that is put again is replaced, not removed
                        for ((k, v) in modified) if (v != null) wouldRemove.remove(k)
                        if (wouldRemove.isNotEmpty()) {
                            total = map.size
                            val verdict = removals.decide(System.currentTimeMillis(), map, wouldRemove)
                            keep = verdict.keep
                            restore = verdict.restore
                        }
                    }
                    if (clear) {
                        val survivors = if (keep.isEmpty()) emptyMap() else map.filterKeys { it in keep }
                        if (survivors.isEmpty()) {
                            wasCleared = true
                        } else if (removedKeys != null) {
                            for (k in map.keys) if (k !in keep) removedKeys.add(k)
                        }
                        if (map.isNotEmpty()) {
                            map.clear()
                            changed.add(null)
                        }
                        pendingClear = true
                        pendingPut.clear()
                        pendingDel.clear()
                        for ((k, v) in survivors) if (v != null) { map[k] = v; pendingPut[k] = v }
                        kept += survivors.size
                        clear = false
                    }
                    for (k in removed) {
                        if (k in keep) { if (map.containsKey(k)) { kept++; keptKeys += k }; continue }
                        removedKeys?.add(k)
                        if (map.containsKey(k)) {
                            map.remove(k)
                            changed.add(k)
                            pendingDel.add(k)
                            pendingPut.remove(k)
                        }
                    }
                    for ((k, v) in modified) {
                        // Like Android, putting null removes the key
                        if (v == null) {
                            if (k in keep) { kept++; keptKeys += k; continue }
                            removedKeys?.add(k)
                            if (map.containsKey(k)) {
                                map.remove(k)
                                changed.add(k)
                                pendingDel.add(k)
                                pendingPut.remove(k)
                            }
                        } else {
                            if (map[k] != v || !map.containsKey(k)) {
                                putKeys?.add(k)
                                map[k] = v
                                changed.add(k)
                                pendingPut[k] = v
                                pendingDel.remove(k)
                            }
                        }
                    }
                    // what the same bulk deletion took out a moment ago comes back
                    for ((k, v) in restore) {
                        if (v != null && !map.containsKey(k)) {
                            map[k] = v
                            changed.add(k)
                            pendingPut[k] = v
                            pendingDel.remove(k)
                            kept++
                            keptKeys += k
                        }
                    }
                    modified.clear()
                    removed.clear()
                }
            }
            if (changed.isNotEmpty()) globalMutationEpoch.incrementAndGet()
            if (kept > 0) WipeGuard.report(file.nameWithoutExtension, kept, total.coerceAtLeast(kept), keptKeys)
            return CommitResult(changed, putKeys ?: emptySet(), removedKeys ?: emptySet(), wasCleared)
        }

        private fun notifyCommitHook(hook: ((String, Set<String>, Set<String>, Boolean) -> Unit)?, result: CommitResult) {
            if (hook == null) return
            if (result.putKeys.isNotEmpty() || result.removedKeys.isNotEmpty() || result.cleared) {
                com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                    runCatching { hook(file.nameWithoutExtension, result.putKeys, result.removedKeys, result.cleared) }
                })
            }
        }

        override fun commit(): Boolean {
            val hook = onCommitted
            val result = commitToMemory(hook != null)
            writeToDiskIfDirty()
            notifyListeners(result.changed)
            notifyCommitHook(hook, result)
            return true
        }

        override fun apply() {
            val hook = onCommitted
            val result = commitToMemory(hook != null)
            if (result.changed.isNotEmpty()) scheduleWrite()
            notifyListeners(result.changed)
            notifyCommitHook(hook, result)
        }
    }
}
