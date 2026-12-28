package com.lagradost.desktop.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties

/**
 * Local-only video library ("Downloads > On this PC") with folder scanning, sidecar subtitle
 * discovery, and per-file resume memory stored strictly outside synced preferences.
 */
object LocalVideos {
    val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "m2ts", "mts", "flv", "wmv", "mpg", "mpeg", "ogv",
    )
    val SUBTITLE_EXTENSIONS = setOf("srt", "vtt", "ass", "ssa", "sub")

    private const val STORE_NAME = "local_videos.properties"
    private const val KEY_FOLDERS = "folders"
    private const val POS_PREFIX = "pos."
    private const val MAX_STORED_PROGRESS = 500

    data class LocalProgress(
        val positionMs: Long,
        val durationMs: Long,
        val updatedAtMs: Long,
    ) {
        val fraction: Float
            get() = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

        val isFinished: Boolean
            get() = durationMs > 0L && positionMs * 100L / durationMs >= 95L

        val canResume: Boolean
            get() = durationMs > 0L && positionMs >= 5_000L && !isFinished
    }

    data class LocalVideoItem(
        val file: File,
        val displayTitle: String,
        val folderName: String,
        val extensionUpper: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val subtitleCount: Int,
        val progress: LocalProgress?,
    )

    private val lock = Any()
    @Volatile private var cachedStoreFile: File? = null
    private var props: Properties? = null

    /** Bumped on folder or progress changes so the Downloads > On this PC UI refreshes cleanly. */
    var version by mutableIntStateOf(0)
        private set

    internal fun defaultStoreFile(): File? =
        if (AndroidRuntime.isInitialized) File(AndroidRuntime.filesDir(), STORE_NAME) else null

    private fun loadLocked(storeFile: File?): Properties {
        if (storeFile == null) return Properties()
        val existing = props
        if (existing != null && cachedStoreFile == storeFile) return existing
        val loaded = Properties()
        if (storeFile.isFile) {
            runCatching {
                storeFile.inputStream().use { loaded.load(it) }
            }
        }
        cachedStoreFile = storeFile
        props = loaded
        return loaded
    }

    private fun saveLocked(storeFile: File?, p: Properties) {
        if (storeFile == null) return
        runCatching {
            storeFile.parentFile?.mkdirs()
            val tmp = File(storeFile.parentFile, "$STORE_NAME.tmp")
            tmp.outputStream().use { p.store(it, "CloudStream Desktop Local Videos (device-only)") }
            try {
                Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), storeFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        bumpVersion()
    }

    private fun bumpVersion() {
        val inc: () -> Unit = { version++ }
        if (java.awt.EventQueue.isDispatchThread()) inc() else java.awt.EventQueue.invokeLater(inc)
    }

    fun pathKey(file: File): String {
        val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            .lowercase(Locale.ROOT)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun defaultVideosDir(): File? {
        val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: return null
        return File(home, "Videos").takeIf { it.isDirectory }
    }

    fun folders(storeFile: File? = defaultStoreFile()): List<File> = synchronized(lock) {
        val raw = loadLocked(storeFile).getProperty(KEY_FOLDERS, "").trim()
        if (raw.isEmpty()) return emptyList()
        raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .map { File(it) }
    }

    fun addFolder(dir: File, storeFile: File? = defaultStoreFile()): Boolean {
        if (!dir.isDirectory) return false
        val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        synchronized(lock) {
            val p = loadLocked(storeFile)
            val current = folders(storeFile).map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            if (current.any { it.equals(canonical, ignoreCase = true) }) return false
            val updated = current + canonical
            p.setProperty(KEY_FOLDERS, updated.joinToString("\n"))
            saveLocked(storeFile, p)
        }
        return true
    }

    fun removeFolder(dir: File, storeFile: File? = defaultStoreFile()): Boolean {
        val canonical = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
        synchronized(lock) {
            val p = loadLocked(storeFile)
            val current = folders(storeFile).map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            val updated = current.filterNot { it.equals(canonical, ignoreCase = true) }
            if (updated.size == current.size) return false
            p.setProperty(KEY_FOLDERS, updated.joinToString("\n"))
            saveLocked(storeFile, p)
        }
        return true
    }

    fun getProgress(file: File?, storeFile: File? = defaultStoreFile()): LocalProgress? {
        if (file == null) return null
        val key = POS_PREFIX + pathKey(file)
        val raw = synchronized(lock) { loadLocked(storeFile).getProperty(key) } ?: return null
        return parseProgress(raw)
    }

    fun getResumeMs(file: File?, storeFile: File? = defaultStoreFile()): Long {
        val prog = getProgress(file, storeFile) ?: return 0L
        return if (prog.canResume) prog.positionMs else 0L
    }

    fun saveProgress(file: File?, positionMs: Long, durationMs: Long, storeFile: File? = defaultStoreFile()) {
        if (file == null || durationMs <= 0L || positionMs < 0L) return
        val key = POS_PREFIX + pathKey(file)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val p = loadLocked(storeFile)
            p.setProperty(key, "$positionMs:$durationMs:$now")
            // Bound total progress entries to keep file compact
            val posKeys = p.stringPropertyNames().filter { it.startsWith(POS_PREFIX) }
            if (posKeys.size > MAX_STORED_PROGRESS) {
                posKeys
                    .sortedBy { parseProgress(p.getProperty(it))?.updatedAtMs ?: 0L }
                    .take(posKeys.size - MAX_STORED_PROGRESS)
                    .forEach { p.remove(it) }
            }
            saveLocked(storeFile, p)
        }
    }

    fun clearProgress(file: File?, storeFile: File? = defaultStoreFile()) {
        if (file == null) return
        val key = POS_PREFIX + pathKey(file)
        synchronized(lock) {
            val p = loadLocked(storeFile)
            if (p.remove(key) != null) {
                saveLocked(storeFile, p)
            }
        }
    }

    fun allProgress(storeFile: File? = defaultStoreFile()): Map<String, LocalProgress> = synchronized(lock) {
        val p = loadLocked(storeFile)
        buildMap {
            for (k in p.stringPropertyNames()) {
                if (!k.startsWith(POS_PREFIX)) continue
                val hash = k.removePrefix(POS_PREFIX)
                parseProgress(p.getProperty(k))?.let { put(hash, it) }
            }
        }
    }

    private fun parseProgress(raw: String?): LocalProgress? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(':')
        if (parts.size < 2) return null
        val pos = parts[0].toLongOrNull() ?: return null
        val dur = parts[1].toLongOrNull() ?: return null
        val updated = parts.getOrNull(2)?.toLongOrNull() ?: 0L
        if (dur <= 0L || pos < 0L) return null
        return LocalProgress(pos.coerceAtMost(dur), dur, updated)
    }

    /** Finds sidecar subtitle files in the same folder matching [video]'s filename stem. */
    fun findSidecarSubtitles(video: File): List<File> {
        val parent = video.parentFile ?: return emptyList()
        val stem = video.nameWithoutExtension.lowercase(Locale.ROOT)
        if (stem.isEmpty()) return emptyList()
        return parent.listFiles()
            ?.filter { f ->
                f.isFile &&
                    f.extension.lowercase(Locale.ROOT) in SUBTITLE_EXTENSIONS &&
                    matchesStem(f.nameWithoutExtension.lowercase(Locale.ROOT), stem)
            }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            .orEmpty()
    }

    private fun matchesStem(subStem: String, videoStem: String): Boolean {
        if (subStem == videoStem) return true
        if (!subStem.startsWith(videoStem)) return false
        val next = subStem.getOrNull(videoStem.length) ?: return true
        return next == '.' || next == '_' || next == '-' || next == ' '
    }

    /** Scans [folders] up to [maxDepth] for local videos, attaching local resume progress and subtitle counts. */
    fun scanFolders(
        folders: List<File>,
        progressByHash: Map<String, LocalProgress> = allProgress(),
        maxDepth: Int = 3,
        maxFiles: Int = 400,
    ): List<LocalVideoItem> {
        val seen = HashSet<String>()
        val found = ArrayList<LocalVideoItem>()

        fun walk(dir: File, rootName: String, depth: Int) {
            if (depth > maxDepth || found.size >= maxFiles || !dir.isDirectory) return
            val children = dir.listFiles() ?: return
            // Pre-index subtitles in this directory once for O(1) stem matching
            val subs = children.filter { it.isFile && it.extension.lowercase(Locale.ROOT) in SUBTITLE_EXTENSIONS }
            for (f in children) {
                if (found.size >= maxFiles) break
                val name = f.name
                if (name.startsWith(".")) continue
                if (f.isDirectory) {
                    walk(f, rootName, depth + 1)
                } else if (f.isFile) {
                    val ext = f.extension.lowercase(Locale.ROOT)
                    if (ext !in VIDEO_EXTENSIONS) continue
                    val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                    if (!seen.add(canon.lowercase(Locale.ROOT))) continue
                    val stemLower = f.nameWithoutExtension.lowercase(Locale.ROOT)
                    val subCount = subs.count { matchesStem(it.nameWithoutExtension.lowercase(Locale.ROOT), stemLower) }
                    val prog = progressByHash[pathKey(f)]
                    found.add(
                        LocalVideoItem(
                            file = f,
                            displayTitle = cleanFileName(f.nameWithoutExtension),
                            folderName = f.parentFile?.name?.ifBlank { rootName } ?: rootName,
                            extensionUpper = ext.uppercase(Locale.ROOT),
                            sizeBytes = f.length(),
                            lastModifiedMs = f.lastModified(),
                            subtitleCount = subCount,
                            progress = prog,
                        ),
                    )
                }
            }
        }

        for (folder in folders) {
            if (folder.isDirectory) {
                walk(folder, folder.name.ifBlank { folder.absolutePath }, 0)
            }
        }

        // In-progress videos first (most recently watched), then newest files on disk
        found.sortWith(
            compareByDescending<LocalVideoItem> { it.progress?.canResume == true }
                .thenByDescending { it.progress?.updatedAtMs ?: 0L }
                .thenByDescending { it.lastModifiedMs },
        )
        return found
    }

    internal fun cleanFileName(raw: String): String =
        raw.replace('.', ' ').replace('_', ' ').replace(Regex("""\s{2,}"""), " ").trim().ifEmpty { raw }

    fun formatTimestamp(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    internal fun clearCacheForTest() {
        synchronized(lock) {
            cachedStoreFile = null
            props = null
        }
    }
}
