package com.lagradost.desktop.notify

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * What airs in the coming days, from AniList's public airing schedule (GraphQL, no key). Marked "in your list" when the title is one the
 * person subscribed to, saved in the library or is continuing.
 */
object AiringSchedule {
    @androidx.compose.runtime.Immutable
    class Airing(
        val mediaId: Int,
        val title: String,
        val alt: String?,
        val cover: String?,
        val episode: Int,
        /** Unix seconds */
        val airingAt: Long,
        val score: Int?,
        val popularity: Int,
        val format: String?,
        val inList: Boolean,
    )

    private class WindowCache(
        val from: Long,
        val to: Long,
        val fetchedAt: Long,
        val items: List<Airing>,
    ) {
        fun covers(reqFrom: Long, reqTo: Long, nowMs: Long): Boolean =
            nowMs - fetchedAt < CACHE_MS && from <= reqFrom && to >= reqTo
    }

    @Volatile private var windowCache: WindowCache? = null
    private const val CACHE_MS = 20L * 60 * 1000
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<List<Airing>>>()

    private const val QUERY = "query(\$from:Int,\$to:Int,\$page:Int){Page(page:\$page,perPage:50){pageInfo{hasNextPage} " +
        "airingSchedules(airingAt_greater:\$from,airingAt_lesser:\$to,sort:TIME){airingAt episode media{id idMal title{romaji english} " +
        "coverImage{large} format isAdult averageScore popularity}}}}"

    /** Normalised title: lower case letters and digits only, so "Re:Zero" and "Re Zero" are the same */
    private fun norm(s: String?): String = s.orEmpty().lowercase().filter { it.isLetterOrDigit() }

    /** AniList ids and normalised names of everything the person follows */
    private fun followed(): Pair<Set<Int>, Set<String>> {
        val ids = HashSet<Int>()
        val names = HashSet<String>()
        fun add(name: String?, sync: Map<String, String>?) {
            norm(name).takeIf { it.length >= 3 }?.let { names += it }
            sync?.get("anilist")?.toIntOrNull()?.let { ids += it }
        }
        runCatching { DataStoreHelper.getAllSubscriptions().forEach { add(it.name, it.syncData) } }
        runCatching { DataStoreHelper.getAllBookmarkedData().forEach { add(it.name, it.syncData) } }
        runCatching { DataStoreHelper.getAllFavorites().forEach { add(it.name, it.syncData) } }
        // what the AniList account is watching counts too (signed in only; the cache of the notification cards)
        AniListProgress.known.values.forEach { ids += it.anilistId; norm(it.name).takeIf { n -> n.length >= 3 }?.let { n -> names += n } }
        return ids to names
    }

    /** Episodes airing between now - 1 h and now + [days] days, soonest first */
    suspend fun upcoming(days: Int = 7, force: Boolean = false): List<Airing> {
        val nowSec = System.currentTimeMillis() / 1000L
        return loadWindow(nowSec - 3600L, nowSec + days * 86400L, force)
    }

    /**
     * The timetable: every episode that airs on the [days] days from [first] (the viewer's own days, midnight to midnight, so what aired
     * earlier today is in it too), soonest first.
     */
    suspend fun timetable(first: LocalDate, days: Int = 7, force: Boolean = false): List<Airing> {
        val zone = ZoneId.systemDefault()
        // AniList's airingAt_greater leaves out the moment itself: an episode at midnight of the first day (00:00 in Japan, where many air) was missing
        val from = first.atStartOfDay(zone).toEpochSecond() - 1L
        val to = first.plusDays(days.toLong()).atStartOfDay(zone).toEpochSecond()
        return loadWindow(from, to, force)
    }

    private suspend fun loadWindow(reqFrom: Long, reqTo: Long, force: Boolean): List<Airing> {
        val now = System.currentTimeMillis()
        if (!force) {
            windowCache?.takeIf { it.covers(reqFrom, reqTo, now) }?.let { cached ->
                return cached.items.filter { it.airingAt > reqFrom && it.airingAt < reqTo }
            }
        }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        // Canonical 7-day window covering both upcoming(7) and timetable(today, 7) (with 1h DST/midnight margin on both ends)
        val canonicalFrom = today.atStartOfDay(zone).toEpochSecond() - 3600L
        val canonicalTo = today.plusDays(8).atStartOfDay(zone).toEpochSecond() + 3600L
        val (fetchFrom, fetchTo) = if (reqFrom >= canonicalFrom && reqTo <= canonicalTo) {
            canonicalFrom to canonicalTo
        } else {
            reqFrom to reqTo
        }
        val key = "$fetchFrom:$fetchTo"
        val deferred = startFetch(key, fetchFrom, fetchTo, force)
        deferred.start()
        val all = deferred.await()
        return all.filter { it.airingAt > reqFrom && it.airingAt < reqTo }
    }

    private fun startFetch(key: String, fetchFrom: Long, fetchTo: Long, force: Boolean): Deferred<List<Airing>> {
        if (force) {
            val fresh = background.async(start = CoroutineStart.LAZY) {
                val items = fetch(fetchFrom.toInt(), fetchTo.toInt(), force = true)
                windowCache = WindowCache(fetchFrom, fetchTo, System.currentTimeMillis(), items)
                items
            }
            inFlight[key] = fresh
            fresh.invokeOnCompletion { inFlight.remove(key, fresh) }
            return fresh
        }
        return inFlight.computeIfAbsent(key) {
            background.async(start = CoroutineStart.LAZY) {
                val items = fetch(fetchFrom.toInt(), fetchTo.toInt(), force = false)
                windowCache = WindowCache(fetchFrom, fetchTo, System.currentTimeMillis(), items)
                items
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(key, d) }
            }
        }
    }

    internal fun clearCacheForTest() {
        windowCache = null
        inFlight.clear()
    }

    // the reading of each page of the answer blocks its thread: on the UI thread (the page asks from a LaunchedEffect) that was a stall of 250 to 300 ms
    // when the timetable was opened for the first time
    private suspend fun fetch(from: Int, to: Int, force: Boolean = false): List<Airing> = withContext(Dispatchers.IO) {
        runCatching { AniListProgress.refresh(force = force) }
        val (ids, names) = followed()
        val out = ArrayList<Airing>()
        var page = 1
        // a whole week of episodes is 300 to 500 (AniList gives 50 a page)
        while (page <= 14) {
            val body = mapOf("query" to QUERY, "variables" to mapOf("from" to from, "to" to to, "page" to page))
            val res = app.post("https://graphql.anilist.co", json = body, timeout = 20)
            val text = res.text
            val json = runCatching { JSONObject(text) }.getOrNull()
            // AniList's own words when it answers without data (it was switched off in October 2026): the page then says so, and no empty timetable is kept as the answer
            if (json != null) com.lagradost.desktop.net.ServiceOutage.requireData("AniList", json)
            if (res.code !in 200..299) {
                val why = com.lagradost.desktop.net.ServiceOutage.reason("AniList", res.code, text)
                    ?: "AniList returned HTTP ${res.code}"
                throw IllegalStateException(why)
            }
            if (json == null || !json.has("data") || json.isNull("data")) {
                throw IllegalStateException("AniList returned no data")
            }
            val data = json.optJSONObject("data")?.optJSONObject("Page") ?: break
            val arr = data.optJSONArray("airingSchedules") ?: break
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val m = e.optJSONObject("media") ?: continue
                if (m.optBoolean("isAdult")) continue
                val t = m.optJSONObject("title")
                val romaji = t?.optString("romaji")?.takeIf { it.isNotBlank() && it != "null" }
                val english = t?.optString("english")?.takeIf { it.isNotBlank() && it != "null" }
                val title = english ?: romaji ?: continue
                val id = m.optInt("id")
                val mine = id in ids || norm(english) in names || norm(romaji) in names
                out += Airing(
                    id, title, if (english != null && romaji != null && english != romaji) romaji else null,
                    m.optJSONObject("coverImage")?.optString("large")?.takeIf { it.isNotBlank() },
                    e.optInt("episode"), e.optLong("airingAt"), m.optInt("averageScore").takeIf { it > 0 }, m.optInt("popularity"),
                    m.optString("format").takeIf { it.isNotBlank() && it != "null" }, mine,
                )
            }
            if (data.optJSONObject("pageInfo")?.optBoolean("hasNextPage") != true) break
            page++
        }
        out
    }
}
