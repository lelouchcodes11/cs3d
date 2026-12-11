package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.utils.PREFERENCES_NAME
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.SharedPreferencesImpl
import dalvik.system.BaseDexClassLoader
import java.io.File

/**
 * Tracks preference keys written by extension code (loaded via [BaseDexClassLoader]) in the main app process,
 * such as API tokens, cookies, or login keys saved from an extension's settings page ([Isolation.openSettings]).
 *
 * Registered keys are allowlisted for sandbox settings sync ([IsolatedHost.settingsSnapshot]) while strict
 * app-reserved prefixes and names remain unconditionally blocked so app secrets never enter the sandbox.
 */
object ExtensionKeyRegistry {
    private const val TAG = "ExtensionKeyRegistry"
    internal const val DEFAULT_STORE = "${AndroidRuntime.PACKAGE_NAME}_preferences"
    internal const val DATA_STORE = PREFERENCES_NAME
    private val TRACKED_STORES = setOf(DEFAULT_STORE, DATA_STORE)

    /**
     * Strict app-reserved key prefixes and names that extension code may never register or sync into the sandbox.
     * Covers app desktop preferences, profile-scoped keys, sync account tokens/IDs, OAuth payloads and client secrets,
     * DataStoreHelper keys (including profile PINs), backups, host download/subtitle/result keys, seen providers, and sync provider keys.
     */
    private val appReservedKey = Regex(
        "^(" +
            "desktop_|" +
            "\\d+/|" +
            "auth_tokens(?:/|$)|" +
            "auth_ids(?:/|$)|" +
            "oauth_payload(?:/|$)|" +
            "sign_in_clients(?:/|$)|" +
            "mal_oauth_|" +
            "data_store_helper(?:/|$)|" +
            "BACKUP_|" +
            "download_header_cache(?:/|$)|" +
            "download_episode_cache(?:/|$)|" +
            "download_resume_2(?:/|$)|" +
            "download_info(?:/|$)|" +
            "download_resume_queue_key(?:/|$)|" +
            "download_queue_key(?:/|$)|" +
            "download_path_key(?:_visual)?(?:/|$)|" +
            "subs_auto_select(?:/|$)|" +
            "subs_auto_download(?:/|$)|" +
            "subs_opensubtitles(?:_|$|/)|" +
            "subs_subdl(?:_|$|/)|" +
            "seen_providers(?:/|$)|" +
            "result_watch_state(?:_data)?(?:/|$)|" +
            "result_subscribed_state_data(?:/|$)|" +
            "result_favorites_state_data(?:/|$)|" +
            "result_resume_watching(?:_2|_migrated)?(?:/|$)|" +
            "result_episode(?:/|$)|" +
            "result_season(?:/|$)|" +
            "result_dub(?:/|$)|" +
            "result_sort(?:/|$)|" +
            "mal_|" +
            "anilist_|" +
            "simkl_|" +
            "kitsu_|" +
            "oauth" +
            ")",
        RegexOption.IGNORE_CASE,
    )

    private val walker: StackWalker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
    private val lock = Any()
    private val keys = HashMap<String, MutableSet<String>>()
    private var loadedFile: File? = null

    /** True if [key] matches an app-reserved prefix or name and must never be registered or synced as extension-owned. */
    fun isAppReserved(key: String): Boolean = key.isBlank() || appReservedKey.containsMatchIn(key)

    /** Installs the SharedPreferences commit hook in the main app process (no-op in the sandbox worker process). */
    fun install() {
        if (System.getProperty("cloudstream.worker") != null) {
            SharedPreferencesImpl.onCommitted = null
            return
        }
        SharedPreferencesImpl.onCommitted = ::onPreferencesCommitted
    }

    /** True if [key] in [store] is registered as extension-owned and passes the app-reserved guard. */
    fun isAllowed(store: String, key: String): Boolean {
        if (store !in TRACKED_STORES || isAppReserved(key)) return false
        return synchronized(lock) {
            ensureLoadedLocked()
            keys[store]?.contains(key) == true
        }
    }

    /** Snapshot of registered keys for [store] (for diagnostics and tests). */
    internal fun registeredKeys(store: String): Set<String> = synchronized(lock) {
        ensureLoadedLocked()
        keys[store]?.toSet().orEmpty()
    }

    /** Clears all registered keys in memory and deletes the persisted registry file (e.g. on Erase all data). */
    fun clear() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            synchronized(lock) {
                keys.clear()
                val file = registryFile()
                loadedFile = file
                runCatching { file?.delete() }
            }
        })
    }

    /** Forces a reload from disk on the next access (used by tests verifying persistence). */
    internal fun reload() {
        synchronized(lock) {
            keys.clear()
            loadedFile = null
            ensureLoadedLocked()
        }
    }

    private fun isExtensionOnStack(): Boolean = walker.walk { frames ->
        frames.anyMatch { it.declaringClass.classLoader is BaseDexClassLoader }
    }

    /** Records validated non-reserved keys synced from the sandboxed worker without triggering an echo-back sync. */
    internal fun recordWorkerKeys(store: String, putKeys: Set<String>, removedKeys: Set<String>) {
        if (store !in TRACKED_STORES) return
        val allowedPuts = putKeys.filter { !isAppReserved(it) }
        val allowedRemovals = removedKeys.filter { !isAppReserved(it) }
        if (allowedPuts.isEmpty() && allowedRemovals.isEmpty()) return
        synchronized(lock) {
            ensureLoadedLocked()
            val set = keys.getOrPut(store) { LinkedHashSet() }
            var changed = false
            for (k in allowedRemovals) {
                if (set.remove(k)) changed = true
            }
            for (k in allowedPuts) {
                if (set.add(k)) changed = true
            }
            if (set.isEmpty()) keys.remove(store)
            if (changed) saveLocked()
        }
    }

    internal fun onPreferencesCommitted(store: String, putKeys: Set<String>, removedKeys: Set<String>, cleared: Boolean) {
        if (store !in TRACKED_STORES) return
        // Fast path: normal app writes to app-reserved prefixes (0/..., desktop_*, result_*, auth_tokens/..., etc.)
        // skip the stack walk completely so playback and UI writes incur minimal overhead.
        val candidatePuts = putKeys.filter { !isAppReserved(it) }
        val candidateRemovals = removedKeys.filter { !isAppReserved(it) }
        if (!cleared && candidatePuts.isEmpty() && candidateRemovals.isEmpty()) return

        if (!isExtensionOnStack()) return

        var registryChanged = false
        var shouldSync = false
        synchronized(lock) {
            ensureLoadedLocked()
            val set = keys.getOrPut(store) { LinkedHashSet() }
            if (cleared) {
                if (set.isNotEmpty()) {
                    set.clear()
                    registryChanged = true
                }
                shouldSync = true
            }
            for (k in candidateRemovals) {
                if (set.remove(k)) registryChanged = true
                shouldSync = true
            }
            for (k in candidatePuts) {
                if (set.add(k)) registryChanged = true
                shouldSync = true
            }
            if (set.isEmpty()) keys.remove(store)
            if (registryChanged) saveLocked()
        }
        if (shouldSync) {
            com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
                IsolatedHost.notifySettingsChanged()
            })
        }
    }

    internal fun registryFile(): File? =
        if (AndroidRuntime.isInitialized) File(AndroidRuntime.dataDir, "isolation/extension_keys.json") else null

    private fun ensureLoadedLocked() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            val file = registryFile() ?: return@Supplier
            if (loadedFile == file) return@Supplier
            keys.clear()
            loadedFile = file
            if (!file.isFile) return@Supplier
            runCatching {
                val tree = mapper.readTree(file)
                if (tree != null && tree.isObject) {
                    tree.properties().forEach { (store, node) ->
                        if (store in TRACKED_STORES && node.isArray) {
                            val set = LinkedHashSet<String>()
                            node.forEach { el ->
                                val k = el.asText()
                                if (!isAppReserved(k)) set.add(k)
                            }
                            if (set.isNotEmpty()) keys[store] = set
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "could not read extension key registry: ${it.message}") }
        })
    }

    private fun saveLocked() {
        com.lagradost.desktop.sandbox.SandboxGate.run(java.util.function.Supplier {
            val file = registryFile() ?: return@Supplier
            loadedFile = file
            runCatching {
                file.parentFile?.mkdirs()
                val root = mapper.createObjectNode()
                for ((store, set) in keys) {
                    if (set.isEmpty()) continue
                    val arr = mapper.createArrayNode()
                    set.sorted().forEach { arr.add(it) }
                    root.set<JsonNode>(store, arr)
                }
                val tmp = File(file.path + ".tmp")
                tmp.writeText(mapper.writeValueAsString(root), Charsets.UTF_8)
                try {
                    java.nio.file.Files.move(
                        tmp.toPath(),
                        file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    file.outputStream().use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "could not save extension key registry: ${it.message}") }
        })
    }
}
