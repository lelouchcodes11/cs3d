package com.lagradost.desktop.notify

import kotlinx.coroutines.sync.withLock
import com.lagradost.desktop.core.writeTextAtomic
import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.EpisodeResponse
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiDubstatusSettings
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * New episodes of the titles the person subscribed to (the bell on a title page).
 *
 * The Android app has a background worker for this; on the desktop nothing ran it, so "Get notified about new episodes" saved the
 * subscription and told nobody. This checks every subscribed title now and then while the app is open (first a little after the start,
 * then every few hours), keeps what it found in a list the Schedule page shows (read / unread) and raises one silent tray notification
 * per new episode when the window is not the one in front.
 */
object UpdateNotices {
    private const val TAG = "UpdateNotices"
    private const val MAX_KEPT = 120
    private val CHECK_EVERY_MS = 3L * 60 * 60 * 1000
    private const val FIRST_CHECK_MS = 90_000L

    class Notice(
        val key: String,
        val title: String,
        val text: String,
        val apiName: String,
        val url: String,
        val poster: String?,
        val posterHeaders: Map<String, String>?,
        val time: Long,
        val read: Boolean,
        val episode: Int?,
    )

    /** Newest first. Compose state: the Schedule page and the badge on the navigation follow it */
    val items = mutableStateListOf<Notice>()

    @Volatile var checking = false
        private set

    val unread: Int get() = items.count { !it.read }

    /**
     * The corner card of new episodes (AppShell): the unread ones of an earlier run when the app opens, then what a check finds. Set once per
     * find; the card clears it when it closes.
     */
    var popup by androidx.compose.runtime.mutableStateOf<List<Notice>>(emptyList())

    /** How far the viewer is: the episode last played here or the AniList progress (the higher), the newest out, AniList's total */
    class Progress(val seen: Int?, val out: Int?, val total: Int?) {
        val behind: Int? get() = if (seen != null && out != null && out > seen) out - seen else null
    }

    /** Episodes seen when the resume point is episode [resumeEpisode]; null when none is */
    internal fun seenBefore(resumeEpisode: Int): Int? = (resumeEpisode - 1).takeIf { it > 0 }

    fun progress(n: Notice): Progress {
        val id = n.key.substringBefore(':').toIntOrNull()
        // the resume point is the episode to play next (the player moves it on once one is 90 % watched, and it stays on one half watched):
        // the episodes before it are the ones seen. Counted as seen, a new episode the viewer had not started showed "Caught up"
        val local = runCatching { DataStoreHelper.getLastWatched(id)?.episode }.getOrNull()?.let { seenBefore(it) }
        val aid = runCatching { DataStoreHelper.getSubscribedData(id)?.syncData?.get("anilist")?.toIntOrNull() }.getOrNull()
        val al = aid?.let { AniListProgress.known[it] }
        val seen = listOfNotNull(local, al?.seen).maxOrNull()
        return Progress(seen, n.episode, al?.total)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var dirty = false
    @Volatile private var pending: List<Notice>? = null
    private val file: File get() = File(AndroidRuntime.dataDir, "notices.json")

    init {
        Runtime.getRuntime().addShutdownHook(Thread({ runCatching { flush() } }, "notices-flush"))
    }

    fun start(aniListDelayMs: Long = 0L) {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            load()
            items.filter { !it.read }.takeIf { it.isNotEmpty() }?.let { kotlinx.coroutines.withContext(Dispatchers.Main) { popup = it } }
            if (aniListDelayMs > 0L) delay(aniListDelayMs)
            runCatching { AniListProgress.refresh() }
            delay(FIRST_CHECK_MS)
            while (true) {
                runCatching { check() }.onFailure { Log.w(TAG, "check failed: $it") }
                delay(CHECK_EVERY_MS)
            }
        }
    }

    /** The "Check now" button */
    fun checkNow() {
        if (checking) return
        scope.launch { runCatching { check() }.onFailure { Log.w(TAG, "check failed: $it") } }
    }

    fun markRead(key: String) {
        val i = items.indexOfFirst { it.key == key }
        if (i < 0 || items[i].read) return
        items[i] = items[i].copy(read = true)
        save()
    }

    fun markAllRead() {
        popup = emptyList()
        if (items.none { !it.read }) return
        for (i in items.indices) if (!items[i].read) items[i] = items[i].copy(read = true)
        save()
    }

    fun remove(key: String) {
        items.removeAll { it.key == key }
        save()
    }

    fun clear() {
        items.clear()
        save()
    }

    private fun Notice.copy(read: Boolean) = Notice(key, title, text, apiName, url, poster, posterHeaders, time, read, episode)

    // ------------------------------------------------------------------ checking

    // the timed check and "Check now" never run together: both could add the same notice, and two rows with one key crash the Notifications tab
    private val checkLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun check() = checkLock.withLock { checkLocked() }

    private suspend fun checkLocked() {
        val subscriptions = DataStoreHelper.getAllSubscriptions()
        if (subscriptions.isEmpty()) return
        checking = true
        try {
            coroutineScope {
                // a few at a time: every one is a request to an extension's site
                subscriptions.chunked(4).forEach { chunk -> chunk.map { s -> async { runCatching { checkOne(s) }.onFailure { Log.w(TAG, "${s.name}: $it") } } }.awaitAll() }
            }
        } finally {
            checking = false
        }
    }

    private suspend fun checkOne(saved: DataStoreHelper.SubscribedData) {
        val id = saved.id ?: return
        val api = APIHolder.getApiFromNameNull(saved.apiName) ?: return
        val response = withTimeoutOrNull(60_000) { api.load(saved.url) as? EpisodeResponse } ?: return
        val ctx = DesktopBootstrap.activityOrNull()
        val dub = DataStoreHelper.getDub(id) ?: if (ctx?.getApiDubstatusSettings()?.contains(DubStatus.Dubbed) == true) DubStatus.Dubbed else DubStatus.Subbed
        val latest = response.getLatestEpisodes()
        val preferred = latest[dub]
        val (isNew, episode) = if (preferred != null) {
            (preferred > (saved.lastSeenEpisodeCount[dub] ?: Int.MIN_VALUE)) to preferred
        } else {
            val e = latest[DubStatus.None] ?: Int.MIN_VALUE
            (e > (saved.lastSeenEpisodeCount[DubStatus.None] ?: Int.MIN_VALUE)) to e
        }
        DataStoreHelper.updateSubscribedData(id, saved, response)
        // a new season: the count above is of the latest season's episodes only, so season 2 episode 1 never beat season 1's episode 12 and no
        // notice came for any of season 2. The season seen last is kept here (the first check only notes it, it does not announce anything)
        val season = latestSeason(response)
        val seasonPrefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)
        val seenSeason = seasonPrefs.getInt("desktop_notice_season_$id", -1)
        if (season != null && season != seenSeason) seasonPrefs.edit().putInt("desktop_notice_season_$id", season).apply()
        val newSeason = season != null && seenSeason >= 0 && season > seenSeason
        if (!(isNew || newSeason) || episode == Int.MIN_VALUE) return
        // with the season in it: "id:3" was the same notice for episode 3 of every season
        val key = if (season != null) "$id:$season:$episode" else "$id:$episode"
        if (items.any { it.key == key }) return
        val text = if (newSeason) "Season $season, episode $episode is out" else "Episode $episode is out"
        val notice = Notice(
            key, saved.name, text, saved.apiName, saved.url, saved.posterUrl, saved.posterHeaders,
            System.currentTimeMillis(), false, episode,
        )
        val added = kotlinx.coroutines.withContext(Dispatchers.Main) {
            if (items.any { it.key == key }) return@withContext false
            items.add(0, notice)
            popup = listOf(notice) + popup.filter { it.key != notice.key }
            while (items.size > MAX_KEPT) items.removeAt(items.size - 1)
            pending = items.toList()
            dirty = true
            true
        }
        if (!added) return
        scope.launch { flush() }
        // the window in front already shows it (the badge), a tray balloon would only be noise
        val inFront = runCatching { com.lagradost.desktop.ui.DesktopUiHost.window?.isActive == true }.getOrDefault(false)
        if (!inFront) {
            val n = android.app.Notification()
            n.title = saved.name
            n.text = com.lagradost.desktop.i18n.Tr.t(text)
            Notifications.post("subscription", id, n)
        }
    }

    // ------------------------------------------------------------------ storage

    /**
     * One save at a time, off the UI thread: marking read on the UI thread used to block on saveLock and write the file synchronously,
     * while checks also save from background threads. A shutdown hook flushes any pending write on exit.
     */
    private val saveLock = Any()

    private fun save() {
        pending = items.toList()
        dirty = true
        scope.launch { flush() }
    }

    private fun flush() {
        synchronized(saveLock) {
            if (!dirty) return
            dirty = false
            val list = pending ?: return
            runCatching {
                val arr = JSONArray()
                for (n in list) arr.put(JSONObject().apply {
                    put("key", n.key); put("title", n.title); put("text", n.text); put("api", n.apiName); put("url", n.url)
                    put("poster", n.poster ?: JSONObject.NULL); put("time", n.time); put("read", n.read); put("ep", n.episode ?: JSONObject.NULL)
                    n.posterHeaders?.let { h -> put("headers", JSONObject(h)) }
                })
                file.writeTextAtomic(arr.toString())
            }.onFailure {
                dirty = true
                Log.w(TAG, "save: $it")
            }
        }
    }

    private suspend fun load() {
        val list = runCatching {
            if (!file.isFile) return@runCatching emptyList()
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val h = o.optJSONObject("headers")?.let { j -> j.keys().asSequence().associateWith { k -> j.optString(k) } }
                Notice(
                    o.optString("key"), o.optString("title"), o.optString("text"), o.optString("api"), o.optString("url"),
                    o.optString("poster").takeIf { it.isNotBlank() && it != "null" }, h, o.optLong("time"), o.optBoolean("read"),
                    if (o.isNull("ep")) null else o.optInt("ep"),
                )
            }
        }.getOrDefault(emptyList()).distinctBy { it.key } // a file saved with a repeated notice (before the lock above) loads again
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            items.clear()
            items.addAll(list)
        }
    }
}

/** The highest season a title lists (null: its episodes have no season) */
internal fun latestSeason(r: EpisodeResponse): Int? = when (r) {
    is com.lagradost.cloudstream3.AnimeLoadResponse -> r.episodes.values.flatten().mapNotNull { it.season }.maxOrNull()
    is com.lagradost.cloudstream3.TvSeriesLoadResponse -> r.episodes.mapNotNull { it.season }.maxOrNull()
    else -> null
}
