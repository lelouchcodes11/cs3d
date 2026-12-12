package com.lagradost.desktop.stats

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.lagradost.desktop.core.writeTextAtomic
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * What Continue watching shows besides the saved progress: the still of the episode and the source it was watched with. The saved resume
 * entry only knows the title's poster; these are kept apart in `resume_extras.json` (not in the synced lists).
 */
object ResumeExtras {
    private const val TAG = "ResumeExtras"
    private val lock = Any()
    private val loadLock = Any()
    private val writeLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val thumbs = LinkedHashMap<Int, String>()
    private val sources = LinkedHashMap<Int, String>()
    @Volatile private var loaded = false
    private var dirty = false
    private var revision by mutableIntStateOf(0)
    private val file: File get() = File(AndroidRuntime.dataDir, "resume_extras.json")

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ runCatching { flush() } }, "resume-extras-flush"))
    }

    private fun bumpRevision() {
        if (java.awt.EventQueue.isDispatchThread()) {
            revision++
        } else {
            java.awt.EventQueue.invokeLater { revision++ }
        }
    }

    private fun loadFromDisk() {
        if (loaded) return
        val changed = synchronized(loadLock) {
            if (loaded) return
            val diskThumbs = LinkedHashMap<Int, String>()
            val diskSources = LinkedHashMap<Int, String>()
            runCatching {
                if (file.isFile) {
                    val root = JSONObject(file.readText())
                    root.optJSONObject("thumbs")?.let { o -> o.keys().forEach { k -> k.toIntOrNull()?.let { id -> diskThumbs[id] = o.optString(k) } } }
                    root.optJSONObject("sources")?.let { o -> o.keys().forEach { k -> k.toIntOrNull()?.let { id -> diskSources[id] = o.optString(k) } } }
                }
            }.onFailure { Log.w(TAG, "load: $it") }
            synchronized(lock) {
                var updated = false
                if (diskThumbs.isNotEmpty()) {
                    val mergedThumbs = LinkedHashMap<Int, String>(diskThumbs.size + thumbs.size)
                    for ((k, v) in diskThumbs) {
                        mergedThumbs[k] = v
                        if (!thumbs.containsKey(k)) updated = true
                    }
                    // Overlay in-memory writes on top so newest writes stay at the tail and are never evicted first.
                    for ((k, v) in thumbs) {
                        mergedThumbs.remove(k)
                        mergedThumbs[k] = v
                    }
                    while (mergedThumbs.size > 300) mergedThumbs.remove(mergedThumbs.keys.first())
                    thumbs.clear()
                    thumbs.putAll(mergedThumbs)
                }
                if (diskSources.isNotEmpty()) {
                    val mergedSources = LinkedHashMap<Int, String>(diskSources.size + sources.size)
                    for ((k, v) in diskSources) {
                        mergedSources[k] = v
                        if (!sources.containsKey(k)) updated = true
                    }
                    for ((k, v) in sources) {
                        mergedSources.remove(k)
                        mergedSources[k] = v
                    }
                    while (mergedSources.size > 300) mergedSources.remove(mergedSources.keys.first())
                    sources.clear()
                    sources.putAll(mergedSources)
                }
                loaded = true
                updated
            }
        }
        if (changed) bumpRevision()
    }

    /** Loads saved episode stills and source labels off the UI thread and notifies Compose observers when entries arrive */
    suspend fun loadAsync() {
        if (loaded) return
        withContext(Dispatchers.IO) { loadFromDisk() }
    }

    /** The still of an episode, by the id of the episode (non-blocking; returns cached value and recomposes when [loadAsync] completes) */
    fun thumbOf(episodeId: Int?): String? {
        revision
        if (episodeId == null) return null
        return synchronized(lock) { thumbs[episodeId] }
    }

    /** The source a title was last watched with, by the id of the title (parent) (non-blocking; returns cached value and recomposes when [loadAsync] completes) */
    fun sourceOf(parentId: Int?): String? {
        revision
        if (parentId == null) return null
        return synchronized(lock) { sources[parentId] }
    }

    fun setThumb(episodeId: Int?, url: String?) {
        if (episodeId == null || url.isNullOrBlank()) return
        val changed = synchronized(lock) {
            if (thumbs[episodeId] == url) return
            thumbs[episodeId] = url
            while (thumbs.size > 300) thumbs.remove(thumbs.keys.first())
            dirty = true
            true
        }
        if (changed) {
            bumpRevision()
            scope.launch { flush() }
        }
    }

    fun setSource(parentId: Int?, name: String?) {
        if (parentId == null || name.isNullOrBlank()) return
        val changed = synchronized(lock) {
            if (sources[parentId] == name) return
            sources.remove(parentId)
            sources[parentId] = name
            while (sources.size > 300) sources.remove(sources.keys.first())
            dirty = true
            true
        }
        if (changed) {
            bumpRevision()
            scope.launch { flush() }
        }
    }

    // serialize disk writes off the UI thread (playback used to block on writeTextAtomic at every episode start)
    private fun flush() {
        synchronized(writeLock) {
            loadFromDisk()
            val text = synchronized(lock) {
                if (!dirty) return
                dirty = false
                val root = JSONObject()
                root.put("thumbs", JSONObject().also { o -> thumbs.forEach { (k, v) -> o.put(k.toString(), v) } })
                root.put("sources", JSONObject().also { o -> sources.forEach { (k, v) -> o.put(k.toString(), v) } })
                root.toString()
            }
            runCatching { file.writeTextAtomic(text) }.onFailure { Log.w(TAG, "save: $it") }
        }
    }

    internal fun resetForTest() {
        synchronized(writeLock) {
            synchronized(loadLock) {
                synchronized(lock) {
                    thumbs.clear()
                    sources.clear()
                    loaded = false
                    dirty = false
                }
            }
        }
        bumpRevision()
    }
}
