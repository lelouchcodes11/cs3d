package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.AndroidRuntime
import java.io.File
import java.util.Locale

/**
 * Disk-backed demuxer cache configuration and maintenance for mpv.
 *
 * When enabled on non-low-end PCs, mpv buffers stream packets to temporary files under
 * `<cacheDir>/video-stream-cache` instead of RAM, allowing generous forward read-ahead
 * and instant backward seeking without high memory usage. Files are deleted automatically
 * by mpv on close; [pruneStale] removes anything left behind by a crash or older than 3 days.
 */
object VideoDiskCache {
    const val SUBDIR_NAME = "video-stream-cache"
    const val DEFAULT_SIZE_MB = 1024
    val ALLOWED_SIZES_MB = listOf(512, 1024, 2048, 5120)
    const val STALE_AGE_MS = 3L * 24 * 60 * 60 * 1000

    data class CacheConfig(
        val onDisk: Boolean,
        val cacheDir: File?,
        val cacheSecs: String,
        val readaheadSecs: String,
        val maxBytes: String,
        val maxBackBytes: String,
    )

    fun normalizeSizeMb(sizeMb: Int): Int =
        ALLOWED_SIZES_MB.minByOrNull { kotlin.math.abs(it - sizeMb) } ?: DEFAULT_SIZE_MB

    fun cacheDir(cacheRoot: File? = defaultCacheRoot()): File? =
        cacheRoot?.let { File(it, SUBDIR_NAME) }

    fun defaultCacheRoot(): File? =
        if (AndroidRuntime.isInitialized) runCatching { AndroidRuntime.cacheDir() }.getOrNull() else null

    /**
     * Resolves mpv demuxer cache parameters. Low-end PC mode always keeps the compact RAM-only
     * budget; normal PCs with [enabled] use disk-backed caching with a large seek window.
     */
    fun resolveConfig(
        enabled: Boolean,
        sizeMb: Int,
        light: Boolean,
        cacheRoot: File? = defaultCacheRoot(),
        headless: Boolean = false,
    ): CacheConfig {
        if (light) {
            return CacheConfig(
                onDisk = false,
                cacheDir = null,
                cacheSecs = "30",
                readaheadSecs = "30",
                maxBytes = "48MiB",
                maxBackBytes = "12MiB",
            )
        }
        val dir = if (enabled && !headless) cacheDir(cacheRoot) else null
        if (enabled && !headless && dir != null) {
            val clampedMb = normalizeSizeMb(sizeMb)
            val backMb = (clampedMb / 2).coerceIn(128, 1024)
            return CacheConfig(
                onDisk = true,
                cacheDir = dir,
                cacheSecs = "180",
                readaheadSecs = "120",
                maxBytes = "${clampedMb}MiB",
                maxBackBytes = "${backMb}MiB",
            )
        }
        return CacheConfig(
            onDisk = false,
            cacheDir = null,
            cacheSecs = "60",
            readaheadSecs = "60",
            maxBytes = "150MiB",
            maxBackBytes = "32MiB",
        )
    }

    /** Deletes orphaned or stale disk-cache files older than [maxAgeMs]. Safe to call on IO at startup. */
    fun pruneStale(
        cacheRoot: File? = defaultCacheRoot(),
        maxAgeMs: Long = STALE_AGE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val dir = cacheDir(cacheRoot) ?: return 0
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (nowMs - f.lastModified() >= maxAgeMs || f.length() == 0L)) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        return removed
    }

    fun diskUsageBytes(cacheRoot: File? = defaultCacheRoot()): Long {
        val dir = cacheDir(cacheRoot) ?: return 0L
        if (!dir.isDirectory) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    /** Clears all non-locked files in the video disk cache directory, returning bytes freed. */
    fun clear(cacheRoot: File? = defaultCacheRoot()): Long {
        val dir = cacheDir(cacheRoot) ?: return 0L
        if (!dir.isDirectory) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            val len = if (f.isFile) f.length() else 0L
            if (runCatching { f.deleteRecursively() }.getOrDefault(false)) {
                freed += len
            }
        }
        return freed
    }

    fun formatSizeOption(sizeMb: Int): String =
        if (sizeMb >= 1024) "${sizeMb / 1024} GB" else "$sizeMb MB"

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return when {
            mb < 1.0 -> String.format(Locale.US, "%d KB", (bytes / 1024.0).toInt().coerceAtLeast(1))
            mb < 1024.0 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
        }
    }
}
