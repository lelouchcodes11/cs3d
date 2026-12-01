package com.lagradost.desktop.stats

import com.lagradost.desktop.core.writeTextAtomic
import android.util.Log
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/**
 * What Continue watching shows besides the saved progress: the still of the episode and the source it was watched with. The saved resume
 * entry only knows the title's poster; these are kept apart in `resume_extras.json` (not in the synced lists).
 */
object ResumeExtras {
    private const val TAG = "ResumeExtras"
    private val lock = Any()
    private val writeLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val thumbs = LinkedHashMap<Int, String>()
    private val sources = LinkedHashMap<Int, String>()
    private var loaded = false
    private var dirty = false
    private val file: File get() = File(AndroidRuntime.dataDir, "resume_extras.json")

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ runCatching { flush() } }, "resume-extras-flush"))
    }

    private fun ensure() {
        if (loaded) return
        loaded = true
        runCatching {
            if (!file.isFile) return
            val root = JSONObject(file.readText())
            root.optJSONObject("thumbs")?.let { o -> o.keys().forEach { k -> k.toIntOrNull()?.let { id -> thumbs[id] = o.optString(k) } } }
            root.optJSONObject("sources")?.let { o -> o.keys().forEach { k -> k.toIntOrNull()?.let { id -> sources[id] = o.optString(k) } } }
        }.onFailure { Log.w(TAG, "load: $it") }
    }

    /** The still of an episode, by the id of the episode */
    fun thumbOf(episodeId: Int?): String? = synchronized(lock) { ensure(); episodeId?.let { thumbs[it] } }

    /** The source a title was last watched with, by the id of the title (parent) */
    fun sourceOf(parentId: Int?): String? = synchronized(lock) { ensure(); parentId?.let { sources[it] } }

    fun setThumb(episodeId: Int?, url: String?) {
        if (episodeId == null || url.isNullOrBlank()) return
        val changed = synchronized(lock) {
            ensure()
            if (thumbs[episodeId] == url) return
            thumbs[episodeId] = url
            while (thumbs.size > 300) thumbs.remove(thumbs.keys.first())
            dirty = true
            true
        }
        if (changed) scope.launch { flush() }
    }

    fun setSource(parentId: Int?, name: String?) {
        if (parentId == null || name.isNullOrBlank()) return
        val changed = synchronized(lock) {
            ensure()
            if (sources[parentId] == name) return
            sources.remove(parentId)
            sources[parentId] = name
            while (sources.size > 300) sources.remove(sources.keys.first())
            dirty = true
            true
        }
        if (changed) scope.launch { flush() }
    }

    // serialize disk writes off the UI thread (playback used to block on writeTextAtomic at every episode start)
    private fun flush() {
        synchronized(writeLock) {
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
}
