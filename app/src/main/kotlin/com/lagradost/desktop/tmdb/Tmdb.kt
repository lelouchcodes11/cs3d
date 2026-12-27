package com.lagradost.desktop.tmdb

import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** A film, series or person's credit from TMDB as a poster; extensions do not own it, so opening it searches them for the title (see openCard) */
class TmdbCard(
    override val name: String,
    override val url: String,
    override var type: TvType?,
    override var posterUrl: String?,
    val year: Int?,
    val genres: List<String>,
    override var score: Score?,
    val tmdbId: Int = 0,
    val isMovie: Boolean = true,
    val backdrop: String? = null,
    val overview: String? = null,
) : SearchResponse {
    override val apiName: String = "TMDB"
    override var posterHeaders: Map<String, String>? = null
    override var id: Int? = null
    override var quality: SearchQuality? = null
}

class TmdbPerson(val id: Int, val name: String, val role: String?, val image: String?)

/** A person of the crew: [group] is the heading of the cast and crew page they are listed under ("Directors", "Writers", "Music" ...), [job] what they did */
class TmdbCrew(val id: Int, val name: String, val job: String, val group: String, val image: String?)
class TmdbReview(val author: String, val rating: Double?, val text: String, val date: String?)
class TmdbProvider(val name: String, val logo: String?)

data class TmdbVideo(
    val key: String,
    val name: String,
    val site: String,
    val type: String,
    val official: Boolean,
    val language: String? = null,
    val country: String? = null,
    val size: Int = 0,
    val publishedAt: String? = null,
) {
    val youtubeUrl: String get() = "https://www.youtube.com/watch?v=$key"
}

class TmdbInfo(
    val id: Int, val isMovie: Boolean, val title: String, val tagline: String?, val overview: String?,
    val rating: Double?, val votes: Int, val runtime: Int?, val status: String?, val date: String?, val certification: String?,
    val genres: List<String>, val studios: List<Pair<Int, String>>, val logo: String?, val backdrop: String?, val poster: String?,
    val backdrops: List<String>, val cast: List<TmdbPerson>, val directors: List<Pair<Int, String>>, val writers: List<Pair<Int, String>>,
    val trailerKey: String?, val reviews: List<TmdbReview>, val providers: List<TmdbProvider>, val similar: List<TmdbCard>,
    val collection: Pair<Int, String>?, val imdbId: String?, val seasons: Int?, val episodes: Int?, val networks: List<Pair<Int, String>>,
    val crew: List<TmdbCrew> = emptyList(),
    /** Where it was made, the language it was made in, what it cost and earned (a film), and the logos of its studios and networks by id */
    val country: String? = null, val language: String? = null, val budget: Long? = null, val revenue: Long? = null, val logos: Map<Int, String> = emptyMap(),
    val originalLanguageCode: String? = null,
    val videos: List<TmdbVideo> = emptyList(),
)

class TmdbPersonInfo(
    val id: Int, val name: String, val bio: String?, val birthday: String?, val deathday: String?, val place: String?,
    val department: String?, val image: String?, val known: List<TmdbCard>, val credits: List<TmdbCard>,
)

/**
 * The Movie Database (themoviedb.org): artwork, cast with photos, ratings, reviews, collections and where a title streams.
 * This product uses the TMDB API but is not endorsed or certified by TMDB. Answers are kept for six hours.
 */
object Tmdb {
    /** A free key for the app; -Dcloudstream.tmdbkey=<key> uses another one */
    private val key: String = System.getProperty("cloudstream.tmdbkey") ?: "167005118451cfe63da18e461dacd1d1"
    private const val BASE = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/"
    private const val TTL_MS = 6 * 3_600_000L

    /**
     * The country of the PC (Windows: Settings > Time & language > Region > Country or region; else the JVM's startup country). NOT
     * `Locale.getDefault()`: the app's own language setting replaces that with a language only ("en"), which has no country, and
     * the "Local" lists and the streaming services then fell back to the United States on every installed copy that had picked English.
     */
    private val systemRegion: String by lazy {
        fun two(s: String?) = s?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
        val windows = runCatching {
            if (!System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).contains("win")) return@runCatching null
            val root = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            val key = "Control Panel\\International\\Geo"
            if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(root, key, "Name"))
                two(com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(root, key, "Name")) else null
        }.getOrNull()
        windows ?: two(System.getProperty("user.country.format")) ?: two(System.getProperty("user.country")) ?: two(Locale.getDefault().country) ?: "US"
    }

    /** The viewer's country, which decides the streaming services, age ratings and the Local lists shown (Settings > Appearance > Title information can name another) */
    val region: String get() = com.lagradost.desktop.ui.fluent.Appearance.tmdbRegion.ifBlank { systemRegion }

    /** Settings > Appearance > Title information: when off no request is made and every call comes back empty */
    val enabled: Boolean get() = com.lagradost.desktop.ui.fluent.Appearance.tmdbEnabled

    /** Countries offered in Settings (TMDB has streaming data for all of them) */
    val regions = linkedMapOf(
        "IN" to "India", "US" to "United States", "GB" to "United Kingdom", "CA" to "Canada", "AU" to "Australia", "DE" to "Germany", "FR" to "France",
        "ES" to "Spain", "IT" to "Italy", "NL" to "Netherlands", "BR" to "Brazil", "MX" to "Mexico", "JP" to "Japan", "KR" to "South Korea",
        "AE" to "United Arab Emirates", "SA" to "Saudi Arabia", "SG" to "Singapore", "ZA" to "South Africa", "TR" to "Turkey", "PH" to "Philippines",
    )

    // Keep at most 24 raw JSONObject trees in memory (large append_to_response trees are ~5-8x JSON text size in heap)
    // and cache parsed compact TmdbInfo DTOs separately (max 64) for fast zero-reparse hits.
    private val cache = object : java.util.LinkedHashMap<String, Pair<Long, JSONObject>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?) = size > 24
    }
    private val infoCache = object : java.util.LinkedHashMap<String, Pair<Long, TmdbInfo>>(72, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, TmdbInfo>>?) = size > 64
    }

    // a logo kept as SVG (networks, studios) is asked for as PNG: TMDB converts it, and the image decoder cannot read SVG (the logo stayed empty)
    fun poster(path: String?, size: String = "w342") = path?.takeIf { it.isNotBlank() && it != "null" }?.let { IMG + size + (if (it.endsWith(".svg", true)) it.dropLast(4) + ".png" else it) }

    /**
     * The answers are kept on the disk too (data/cache/tmdb): an answer under 3 days old is used at once (a slow connection: the page does not wait for
     * TMDB), an older one is used when TMDB does not answer or while a fresh one is fetched for the next time, and every answer lands there.
     */
    private object Disk {
        private const val FRESH_MS = 3L * 24 * 3_600_000L
        private const val GIVE_UP_MS = 30L * 24 * 3_600_000L
        private val writes = java.util.concurrent.atomic.AtomicInteger(0)

        private fun dir() = java.io.File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "cache/tmdb")

        private val API_KEY_REGEX = Regex("api_key=[^&]+&?")
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val sha1Local = ThreadLocal.withInitial { java.security.MessageDigest.getInstance("SHA-1") }

        private fun hex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        private fun file(url: String): java.io.File {
            val noKey = url.replace(API_KEY_REGEX, "")
            val md = sha1Local.get()
            md.reset()
            val hash = hex(md.digest(noKey.toByteArray()))
            return java.io.File(dir(), "$hash.json")
        }

        /** the saved answer and how old it is (ms), when there is one that is not older than a month */
        fun read(url: String): Pair<String, Long>? = runCatching {
            val f = file(url)
            if (!f.isFile) return null
            val age = (System.currentTimeMillis() - f.lastModified()).coerceAtLeast(0L)
            if (age > GIVE_UP_MS) null else f.readText() to age
        }.getOrNull()

        /** lists of what is on now (trending, popular, in cinemas, discover) go stale in a day; a title's page, credits or images hold for days */
        fun fresh(url: String, age: Long) = age < (if (LISTS.containsMatchIn(url)) 24L * 3_600_000L else FRESH_MS)

        private val LISTS = Regex("/(trending|popular|now_playing|upcoming|airing_today|on_the_air|top_rated|discover)")

        fun write(url: String, text: String) {
            runCatching {
                val f = file(url)
                f.parentFile?.mkdirs()
                val tmp = java.io.File(f.parentFile, "${f.name}.${Thread.currentThread().threadId()}.${System.nanoTime()}.tmp")
                try {
                    tmp.writeText(text)
                    try {
                        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: Exception) {
                        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
                // now and then: no more than ~600 answers (a title's page is ~100 KB), the oldest go first
                if (writes.incrementAndGet() % 40 == 0) {
                    val all = f.parentFile?.listFiles { x -> x.name.endsWith(".json") }.orEmpty()
                    if (all.size > 600) all.sortedBy { it.lastModified() }.take(all.size - 500).forEach { it.delete() }
                }
            }
        }
    }

    private val background = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<JSONObject?>>()
    private val titlePathRegex = Regex("""/(movie|tv)/(\d+)\?""")

    private fun valid(j: JSONObject) = !(j.has("status_code") && !j.has("id") && !j.has("results"))

    private fun evictInfoCacheForUrl(url: String) {
        val m = titlePathRegex.find(url) ?: return
        val prefix = (if (m.groupValues[1] == "movie") "m" else "t") + ":" + m.groupValues[2] + ":"
        synchronized(infoCache) {
            val it = infoCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().key.startsWith(prefix)) it.remove()
            }
        }
    }

    private suspend fun fetch(url: String): JSONObject? {
        // the pages ask from a LaunchedEffect, i.e. on the UI thread: reading the body there was a stall of 40 to 100 ms per answer, and parsing it (a title's
        // page is ~100 KB) and writing it to the disk cache showed up in the UI thread's profile at start-up too. All of it runs on the IO pool.
        val deferred = inFlight.computeIfAbsent(url) {
            background.async(start = CoroutineStart.LAZY) {
                val host = "api.themoviedb.org"
                var text = try {
                    app.get(url, timeout = 4).text
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                ensureActive()
                if (text == null && com.lagradost.desktop.net.PublicDns.enabled && com.lagradost.desktop.net.Quarantine.hasRecentConnectFailure(host)) {
                    // First attempt hit an ISP DNS sinkhole and quarantined it; retry once with a fresh Call on PublicDns.
                    text = try {
                        app.get(url, timeout = 10).text
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    ensureActive()
                }
                val body = text ?: return@async null
                val j = runCatching { JSONObject(body) }.getOrNull() ?: return@async null
                if (!valid(j)) return@async null
                ensureActive()
                if (enabled) {
                    synchronized(cache) {
                        cache[url] = System.currentTimeMillis() to j
                        evictInfoCacheForUrl(url)
                    }
                }
                Disk.write(url, body)
                j
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(url, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    internal const val STALE_REVALIDATE_COOLDOWN_MS = 60_000L

    /** Evicts oldest in-memory TMDB JSON trees and parsed DTOs down to [keep] entries to reclaim heap when minimized or playing video. */
    fun trimCache(keep: Int = 16) {
        val target = keep.coerceAtLeast(0)
        synchronized(cache) {
            if (target == 0) {
                cache.clear()
            } else {
                val it = cache.entries.iterator()
                while (cache.size > target && it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
        synchronized(infoCache) {
            if (target == 0) {
                infoCache.clear()
            } else {
                val it = infoCache.entries.iterator()
                while (infoCache.size > target && it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }
    }

    internal fun clearCacheForTest() {
        synchronized(cache) { cache.clear() }
        synchronized(infoCache) { infoCache.clear() }
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
    }

    suspend fun json(path: String, vararg params: Pair<String, String>): JSONObject? =
        jsonEntry(path, *params)?.third

    private suspend fun jsonEntry(path: String, vararg params: Pair<String, String>): Triple<String, Long, JSONObject>? {
        if (!enabled) return null
        currentCoroutineContext().ensureActive()
        val query = (listOf("api_key" to key, "language" to "en-US") + params).joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }
        val url = "$BASE$path?$query"
        synchronized(cache) { cache[url] }?.let { (at, j) -> if (System.currentTimeMillis() - at < TTL_MS) return Triple(url, at, j) }
        val parsed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            Disk.read(url)?.let { (text, age) -> runCatching { JSONObject(text) }.getOrNull()?.takeIf { valid(it) }?.let { it to age } }
        }
        if (parsed != null) {
            val (j, age) = parsed
            val now = System.currentTimeMillis()
            // Stale disk entries get a short in-memory cooldown so repeated calls while offline or during
            // background refresh do not repeatedly re-read/re-parse the disk file and re-launch fetches.
            val cachedAt = if (age >= TTL_MS) {
                (now - TTL_MS + STALE_REVALIDATE_COOLDOWN_MS).coerceAtLeast(0L)
            } else {
                (now - age).coerceAtLeast(0L)
            }
            synchronized(cache) { cache[url] = cachedAt to j }
            // Stale-while-revalidate: serve cached Explore/metadata immediately so Search never stalls on skeletons, refreshing in background.
            if (age >= TTL_MS || !Disk.fresh(url, age)) background.launch { fetch(url) }
            return Triple(url, cachedAt, j)
        }
        val fetched = fetch(url) ?: return null
        val cachedAt = synchronized(cache) { cache[url]?.first } ?: System.currentTimeMillis()
        return Triple(url, cachedAt, fetched)
    }

    // ------------------------------------------------------------------ lists (Explore, collections)

    private fun year(date: String?) = date?.take(4)?.toIntOrNull()

    private fun card(o: JSONObject, forceMovie: Boolean?): TmdbCard? {
        val movie = forceMovie ?: (o.optString("media_type", if (o.has("title")) "movie" else "tv") == "movie")
        val name = (if (movie) o.optString("title") else o.optString("name")).takeIf { it.isNotBlank() } ?: return null
        val poster = poster(o.optString("poster_path")) ?: return null
        val id = o.optInt("id")
        val anime = !movie && o.optString("original_language") == "ja" && o.optJSONArray("genre_ids")?.let { a -> (0 until a.length()).any { a.getInt(it) == 16 } } == true
        return TmdbCard(
            name = name, url = "tmdb:${if (movie) "movie" else "tv"}:$id",
            type = if (movie) TvType.Movie else if (anime) TvType.Anime else TvType.TvSeries, posterUrl = poster,
            year = year(if (movie) o.optString("release_date") else o.optString("first_air_date")),
            genres = o.optJSONArray("genre_ids")?.let { a -> (0 until a.length()).mapNotNull { genreNames[a.getInt(it)] } }.orEmpty(),
            score = Score.from10(o.optDouble("vote_average").takeIf { !it.isNaN() && it > 0 }), tmdbId = id, isMovie = movie,
            backdrop = poster(o.optString("backdrop_path"), "w780"), overview = o.optString("overview").takeIf { it.isNotBlank() },
        )
    }

    private fun cards(arr: JSONArray?, forceMovie: Boolean?): List<TmdbCard> =
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { card(arr.getJSONObject(it), forceMovie) }

    /** A TMDB list such as "/movie/popular" or "/discover/tv"; [forceMovie] null for lists that mix both (trending/all) */
    suspend fun list(path: String, forceMovie: Boolean?, vararg params: Pair<String, String>): List<TmdbCard> =
        withContext(Dispatchers.IO) {
            cards(json(path, *params)?.optJSONArray("results"), forceMovie)
        }

    suspend fun collection(id: Int): Pair<String, List<TmdbCard>>? = withContext(Dispatchers.IO) {
        val j = json("/collection/$id") ?: return@withContext null
        j.optString("name") to cards(j.optJSONArray("parts"), true).sortedBy { it.year ?: 9999 }
    }

    // ------------------------------------------------------------------ one title

    private val imdbRegex = Regex("tt\\d{6,10}")
    private val tmdbRegex = Regex("tmdb\\W{1,6}(\\d{1,9})", RegexOption.IGNORE_CASE)
    private val bracketRegex = Regex("[\\[(][^\\])]*[\\])]")
    private val audioTagRegex = Regex("(?i)\\b(hindi|tamil|telugu|english|dubbed|dual audio|multi audio|sub|dub|uncut)\\b")
    private val seasonSuffixRegex = Regex("(?i)\\s*[-:]?\\s*season\\s*\\d+.*$")
    private val multiSpaceRegex = Regex("\\s+")
    private val trailingYearRegex = Regex("""\b(19|20)\d{2}\s*$""")

    /** "Raw (Hindi) [Dub]" -> "Raw", "Naruto - Season 2" -> "Naruto" */
    internal fun cleanTitle(t: String): String = t
        .replace(bracketRegex, " ")
        .replace(audioTagRegex, " ")
        .replace(seasonSuffixRegex, "")
        .replace(multiSpaceRegex, " ").trim()

    /**
     * Whether what TMDB answered is the title the extension showed. A search takes its first result when none is named alike, and a wrong
     * picture on a billboard is worse than the extension's own: only a title that is the same, or contains the other, passes.
     */
    fun sameTitle(shown: String, found: String): Boolean {
        fun norm(s: String) = cleanTitle(s).lowercase().filter { it.isLetterOrDigit() }
        val a = norm(shown)
        val b = norm(found)
        if (a.length < 3 || b.length < 3) return a == b
        return a == b || a.contains(b) || b.contains(a)
    }

    // ------------------------------------------------------------------ the entry chosen by hand ("Wrong match?")

    private val matchPrefs get() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
    private fun matchKey(title: String, isMovie: Boolean) = "tmdb_match/" + (if (isMovie) "m/" else "t/") + cleanTitle(title).lowercase().filter { it.isLetterOrDigit() }

    /** Changes with every choice: a title page reads it to look again */
    var matchVersion by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    /** (is a film, TMDB id) chosen for this title; id 0 = "no match"; null = found automatically */
    fun chosenMatch(title: String, isMovie: Boolean): Pair<Boolean, Int>? {
        val v = matchPrefs.getString(matchKey(title, isMovie), null) ?: return null
        if (v == "none") return isMovie to 0
        return (v.substringBefore(':') == "movie") to (v.substringAfter(':').toIntOrNull() ?: return null)
    }

    /** [card] null with [none] = do not use TMDB for this title; both null/false = back to automatic */
    fun chooseMatch(title: String, isMovie: Boolean, card: TmdbCard?, none: Boolean = false) {
        val key = matchKey(title, isMovie)
        matchPrefs.edit().apply {
            when {
                card != null -> putString(key, (if (card.isMovie) "movie:" else "tv:") + card.tmdbId)
                none -> putString(key, "none")
                else -> remove(key)
            }
        }.apply()
        matchVersion++
    }

    /** Films and series for the "Wrong match?" search, best first ("Title 2019" narrows by year) */
    suspend fun searchCandidates(query: String): List<TmdbCard> = withContext(Dispatchers.IO) {
        val y = trailingYearRegex.find(query.trim())?.value?.trim()
        val q = if (y != null) query.trim().removeSuffix(y).trim() else query.trim()
        if (q.isBlank()) return@withContext emptyList()
        val all = cards(json("/search/multi", "query" to q)?.optJSONArray("results"), null)
        if (y != null) all.sortedBy { if (it.year == y.toInt()) 0 else 1 } else all
    }

    /**
     * What TMDB knows about a title an extension showed. The ids the extension gave (IMDb, TMDB) are used first, then a search by
     * name and year; null when nothing fits.
     */
    /** One result of a TMDB search, as [bestNamed] weighs it */
    internal class SearchHit(val name: String, val original: String?, val year: Int?, val animated: Boolean)

    private fun searchKey(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * The index of the result that has the title [name] (its English or its original title, ignoring case and punctuation), or null when
     * none has. Of several (a remake, a live-action version of an anime) the animated one for an [anime], then the one of [year] or the
     * nearest to it, then TMDB's order.
     */
    internal fun bestNamed(hits: List<SearchHit>, name: String, year: Int?, anime: Boolean): Int? {
        val want = searchKey(name)
        if (want.isEmpty()) return null
        val named = hits.indices.filter { i -> searchKey(hits[i].name) == want || hits[i].original?.let { searchKey(it) == want } == true }
        return named.minWithOrNull(compareBy<Int>(
            { i -> if (anime && !hits[i].animated) 1 else 0 },
            { i -> if (year == null) 0 else hits[i].year?.let { kotlin.math.abs(it - year) } ?: 1000 },
            { i -> i },
        ))
    }

    suspend fun info(title: String, year: Int?, isMovie: Boolean, hints: Collection<String>, anime: Boolean = false): TmdbInfo? = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext null
        // the viewer said which entry it is ("Wrong match?" on the title page), or that none is
        chosenMatch(title, isMovie)?.let { (m, chosen) -> return@withContext if (chosen > 0) load(chosen, m) else null }
        val joined = hints.joinToString(" ")
        var id = tmdbRegex.find(joined)?.groupValues?.get(1)?.toIntOrNull()
        var movie = isMovie
        if (id == null) {
            val imdb = imdbRegex.find(joined)?.value
            if (imdb != null) {
                val f = json("/find/$imdb", "external_source" to "imdb_id")
                // an entry without a number (id 0) is no match: it stopped the search by name, and the page got no artwork at all
                f?.optJSONArray(if (isMovie) "movie_results" else "tv_results")?.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }?.let { id = it }
                if (id == null) {
                    // the extension may call a series a film or the other way round
                    f?.optJSONArray(if (isMovie) "tv_results" else "movie_results")?.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }?.let { id = it; movie = !isMovie }
                }
            }
        }
        if (id == null) {
            val names = listOf(title, cleanTitle(title)).filter { it.isNotBlank() }.distinct()
            // a title of the same name is looked for in every search first (the name as shown and cleaned, with the year and without). The first
            // result of a search narrowed by year was taken when none had the name: the year an extension gives is often that of a later season,
            // and that search then found another series of that year ("Talking Bad" for "Breaking Bad" 2013)
            var anyFirst: Int? = null
            var plainFirst: Int? = null
            search@ for (n in names) for (y in listOf(year, null).distinct()) {
                val res = json(
                    if (isMovie) "/search/movie" else "/search/tv", "query" to n,
                    *(if (y != null) arrayOf((if (isMovie) "year" else "first_air_date_year") to y.toString()) else emptyArray()),
                )?.optJSONArray("results") ?: continue
                val all = (0 until res.length()).mapNotNull { res.optJSONObject(it) }
                if (all.isEmpty()) continue
                val hits = all.map {
                    SearchHit(
                        if (isMovie) it.optString("title") else it.optString("name"),
                        (if (isMovie) it.optString("original_title") else it.optString("original_name")).takeIf { s -> s.isNotBlank() },
                        this@Tmdb.year(if (isMovie) it.optString("release_date") else it.optString("first_air_date")),
                        it.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).any { i -> g.optInt(i) == 16 } } == true,
                    )
                }
                val named = bestNamed(hits, n, year, anime)
                if (named != null) { id = all[named].optInt("id"); break@search }
                if (anyFirst == null) anyFirst = all[0].optInt("id")
                if (plainFirst == null && y == null) plainFirst = all[0].optInt("id")
            }
            // none has the name (a translated title): TMDB's best guess, from a search not narrowed by year when there was one
            if (id == null) id = plainFirst ?: anyFirst
        }
        val tid = id?.takeIf { it > 0 } ?: return@withContext null
        load(tid, movie)
    }

    private fun names(arr: JSONArray?, field: String = "name"): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString(field)?.takeIf { s -> s.isNotBlank() } }

    private fun idNames(arr: JSONArray?): List<Pair<Int, String>> =
        if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { it.optInt("id") to it.optString("name") }?.takeIf { (id, n) -> id > 0 && n.isNotBlank() } }

    /** Everything a studio ([company]) or a TV network made, most popular first */
    suspend fun byMaker(id: Int, company: Boolean, movie: Boolean): List<TmdbCard> =
        list("/discover/${if (movie) "movie" else "tv"}", movie, (if (company) "with_companies" else "with_networks") to id.toString(), "sort_by" to "popularity.desc")

    private val CREATOR_JOBS = setOf("Creator", "Series Composition")
    private val WRITER_JOBS = setOf("Writer", "Screenplay", "Story", "Novel", "Author", "Teleplay", "Original Story", "Characters", "Script", "Original Concept")
    private val MUSIC_JOBS = setOf("Original Music Composer", "Music", "Composer", "Theme Song Performance", "Songs", "Music Supervisor")
    private val CINEMA_JOBS = setOf("Director of Photography", "Cinematography")
    private val EDIT_JOBS = setOf("Editor", "Film Editor")
    private val DESIGN_JOBS = setOf("Production Design", "Art Direction", "Character Designer", "Character Design", "Animation Director", "Chief Animation Director", "Original Character Design", "Key Animation")

    /** The crew by what they did: one heading per kind of work, the people of a heading in the order TMDB lists them (most important first) */
    private fun crewGroup(job: String): String? = when {
        job == "Director" || job == "Co-Director" || job == "Series Director" -> "Directors"
        job in CREATOR_JOBS -> "Creators"
        job in WRITER_JOBS -> "Writers"
        job.contains("Producer", true) && !job.contains("Associate", true) && !job.contains("Co-", true) && !job.contains("Line", true) -> "Producers"
        job in MUSIC_JOBS -> "Music"
        job in CINEMA_JOBS -> "Cinematography"
        job in EDIT_JOBS -> "Editing"
        job in DESIGN_JOBS -> "Design and animation"
        else -> null
    }

    /** The `crew` array of a film's credits, a series' aggregate credits (jobs with episode counts) or a season's credits */
    private fun parseCrew(crew: JSONArray?): List<TmdbCrew> = if (crew == null) emptyList() else (0 until crew.length()).map { crew.getJSONObject(it) }.flatMap { o ->
        // a series lists the jobs of a person under "jobs" (with the number of episodes), a film has the one "job"
        val jobs = o.optJSONArray("jobs")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.sortedByDescending { it.optInt("episode_count") }.map { it.optString("job") } }
            ?: listOf(o.optString("job"))
        jobs.filter { it.isNotBlank() }.mapNotNull { job -> crewGroup(job)?.let { g -> TmdbCrew(o.optInt("id"), o.optString("name"), job, g, poster(o.optString("profile_path"), "w185")) } }
    }.filter { it.id > 0 && it.name.isNotBlank() }
        // a person with two jobs under the same heading is shown once, with both jobs
        .groupBy { it.group to it.id }.values.map { same -> TmdbCrew(same[0].id, same[0].name, same.map { it.job }.distinct().take(2).joinToString(", "), same[0].group, same.firstNotNullOfOrNull { it.image }) }
        .groupBy { it.group }.flatMap { (_, people) -> people.take(12) }

    private fun parseCast(arr: JSONArray?, limit: Int): List<TmdbPerson> {
        if (arr == null) return emptyList()
        val n = minOf(arr.length(), limit)
        return List(n) { i ->
            val it = arr.getJSONObject(i)
            TmdbPerson(it.optInt("id"), it.optString("name"), (it.optString("character").ifBlank { it.optJSONArray("roles")?.optJSONObject(0)?.optString("character").orEmpty() }).takeIf { s -> s.isNotBlank() }, poster(it.optString("profile_path"), "w185"))
        }
    }

    /** A title by its TMDB id (the full cast page opens with the id of the title page it came from) */
    suspend fun byId(id: Int, movie: Boolean): TmdbInfo? = withContext(Dispatchers.IO) { load(id, movie) }

    /** The cast and crew of one season of a series (season 0: the specials) */
    suspend fun seasonCredits(tvId: Int, season: Int): Pair<List<TmdbPerson>, List<TmdbCrew>>? = withContext(Dispatchers.IO) {
        val j = json("/tv/$tvId/season/$season/credits") ?: return@withContext null
        parseCast(j.optJSONArray("cast"), 60) to parseCrew(j.optJSONArray("crew"))
    }

    /** Preferred ISO 639-1 language for localized trailers: player audio preference first, then app language. */
    fun preferredTrailerLanguage(): String {
        val audioPref = runCatching {
            com.lagradost.cloudstream3.ui.player.CS3IPlayer.preferredAudioTrackLanguage
                ?: androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
                    .getString(com.lagradost.desktop.ui.screens.player.PlayerSession.AUDIO_LANG_KEY, null)
        }.getOrNull()
        return TrailerResolver.normalizeLanguageCode(audioPref)
            ?: TrailerResolver.normalizeLanguageCode(com.lagradost.desktop.i18n.Tr.code)
            ?: "en"
    }

    internal fun parseVideos(arr: JSONArray?): List<TmdbVideo> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val key = o.optString("key").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            TmdbVideo(
                key = key,
                name = o.optString("name"),
                site = o.optString("site"),
                type = o.optString("type"),
                official = o.optBoolean("official"),
                language = o.optString("iso_639_1").takeIf { it.isNotBlank() && it != "null" },
                country = o.optString("iso_3166_1").takeIf { it.isNotBlank() && it != "null" },
                size = o.optInt("size", 0),
                publishedAt = o.optString("published_at").takeIf { it.isNotBlank() && it != "null" },
            )
        }
    }

    /** Fetches TMDB videos filtered to [languages] (plus unlabelled entries), off the Main thread. */
    suspend fun videosForLanguages(id: Int, isMovie: Boolean, languages: Collection<String>): List<TmdbVideo> = withContext(Dispatchers.IO) {
        val kind = if (isMovie) "movie" else "tv"
        val include = (languages.mapNotNull { TrailerResolver.normalizeLanguageCode(it) } + "null").distinct().joinToString(",")
        val j = json("/$kind/$id/videos", "include_video_language" to include)
        ensureActive()
        parseVideos(j?.optJSONArray("results"))
    }

    private suspend fun load(id: Int, movie: Boolean): TmdbInfo? {
        if (!enabled) return null
        val prefLang = preferredTrailerLanguage()
        val infoKey = "${if (movie) "m" else "t"}:$id:$region:$prefLang"
        synchronized(infoCache) { infoCache[infoKey] }?.let { (at, cached) ->
            if (System.currentTimeMillis() - at < TTL_MS) return cached
        }
        val kind = if (movie) "movie" else "tv"
        val append = (if (movie) "credits" else "aggregate_credits") + ",images,videos,reviews,recommendations,external_ids,watch/providers," + if (movie) "release_dates" else "content_ratings"
        val videoLangs = listOfNotNull(prefLang, "en", "null").distinct().joinToString(",")
        val (url, entryAt, j) = jsonEntry("/$kind/$id", "append_to_response" to append, "include_image_language" to "en,null", "include_video_language" to videoLangs) ?: return null
        // a series lists only a few people under credits; aggregate_credits has everyone who played in it, with their roles
        val credits = j.optJSONObject(if (movie) "credits" else "aggregate_credits")
        val crew = credits?.optJSONArray("crew")
        fun crewBy(vararg jobs: String): List<Pair<Int, String>> = if (crew == null) emptyList() else
            (0 until crew.length()).map { crew.getJSONObject(it) }.filter { it.optString("job") in jobs }.map { it.optInt("id") to it.optString("name") }.distinctBy { it.first }.take(4)
        val cast = parseCast(credits?.optJSONArray("cast"), 40)
        val crewList = parseCrew(crew)
        val images = j.optJSONObject("images")
        val logo = images?.optJSONArray("logos")?.let { a ->
            val all = (0 until a.length()).map { a.getJSONObject(it) }
            (all.filter { it.optString("iso_639_1") == "en" }.ifEmpty { all }).maxByOrNull { it.optDouble("vote_average", 0.0) }
        }?.let { poster(it.optString("file_path"), "w500") }
        val backdrops = images?.optJSONArray("backdrops")?.let { a ->
            val out = ArrayList<String>(minOf(a.length(), 18))
            for (i in 0 until a.length()) {
                val p = poster(a.getJSONObject(i).optString("file_path"), "w780")
                if (p != null) {
                    out.add(p)
                    if (out.size >= 18) break
                }
            }
            out
        }.orEmpty()
        val parsedVideos = parseVideos(j.optJSONObject("videos")?.optJSONArray("results"))
        val origLangCode = j.optString("original_language").takeIf { it.isNotBlank() && it != "null" }
        val trailer = TrailerResolver.select(parsedVideos, prefLang, origLangCode, region).defaultCandidate?.key
            ?: parsedVideos.firstOrNull { it.site.equals("YouTube", true) }?.key
        val reviews = j.optJSONObject("reviews")?.optJSONArray("results")?.let { a ->
            val n = minOf(a.length(), 8)
            (0 until n).mapNotNull { i ->
                val it = a.getJSONObject(i)
                val text = it.optString("content").takeIf { s -> s.isNotBlank() } ?: return@mapNotNull null
                TmdbReview(it.optString("author").ifBlank { it.optJSONObject("author_details")?.optString("username").orEmpty() }.ifBlank { "Anonymous" },
                    it.optJSONObject("author_details")?.optDouble("rating")?.takeIf { r -> !r.isNaN() && r > 0 }, text.replace("\r\n", "\n"), it.optString("created_at").take(10).takeIf { s -> s.isNotBlank() })
            }
        }.orEmpty()
        val regionProviders = j.optJSONObject("watch/providers")?.optJSONObject("results")?.optJSONObject(region)
        val providers = listOf("flatrate", "free", "ads").flatMap { t -> regionProviders?.optJSONArray(t)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty() }
            .distinctBy { it.optInt("provider_id") }.take(10).map { TmdbProvider(it.optString("provider_name"), poster(it.optString("logo_path"), "w92")) }
        val certification = if (movie) {
            j.optJSONObject("release_dates")?.optJSONArray("results")?.let { a ->
                val all = (0 until a.length()).map { a.getJSONObject(it) }
                (all.firstOrNull { it.optString("iso_3166_1") == this.region } ?: all.firstOrNull { it.optString("iso_3166_1") == "US" })?.optJSONArray("release_dates")
                    ?.let { r -> (0 until r.length()).map { r.getJSONObject(it).optString("certification") }.firstOrNull { it.isNotBlank() } }
            }
        } else {
            j.optJSONObject("content_ratings")?.optJSONArray("results")?.let { a ->
                val all = (0 until a.length()).map { a.getJSONObject(it) }
                (all.firstOrNull { it.optString("iso_3166_1") == this.region } ?: all.firstOrNull { it.optString("iso_3166_1") == "US" })?.optString("rating")?.takeIf { it.isNotBlank() }
            }
        }
        val col = j.optJSONObject("belongs_to_collection")?.let { it.optInt("id") to it.optString("name") }?.takeIf { it.first > 0 }
        return TmdbInfo(
            id = id, isMovie = movie, title = (if (movie) j.optString("title") else j.optString("name")),
            tagline = j.optString("tagline").takeIf { it.isNotBlank() }, overview = j.optString("overview").takeIf { it.isNotBlank() },
            rating = j.optDouble("vote_average").takeIf { !it.isNaN() && it > 0 }, votes = j.optInt("vote_count"),
            runtime = if (movie) j.optInt("runtime").takeIf { it > 0 } else j.optJSONArray("episode_run_time")?.optInt(0)?.takeIf { it > 0 },
            status = j.optString("status").takeIf { it.isNotBlank() }, date = (if (movie) j.optString("release_date") else j.optString("first_air_date")).takeIf { it.isNotBlank() },
            certification = certification, genres = names(j.optJSONArray("genres")), studios = idNames(j.optJSONArray("production_companies")).take(5),
            logo = logo, backdrop = poster(j.optString("backdrop_path"), "w1280"), poster = poster(j.optString("poster_path"), "w500"),
            backdrops = backdrops, cast = cast,
            directors = if (movie) crewBy("Director") else idNames(j.optJSONArray("created_by")),
            writers = crewBy("Writer", "Screenplay", "Story", "Novel"),
            trailerKey = trailer, reviews = reviews, providers = providers,
            similar = cards(j.optJSONObject("recommendations")?.optJSONArray("results"), movie),
            collection = col, imdbId = j.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") } ?: j.optString("imdb_id").takeIf { it.startsWith("tt") },
            seasons = j.optInt("number_of_seasons").takeIf { it > 0 }, episodes = j.optInt("number_of_episodes").takeIf { it > 0 },
            networks = idNames(j.optJSONArray("networks")),
            crew = crewList,
            country = (j.optJSONArray("origin_country")?.optString(0)?.takeIf { it.isNotBlank() } ?: j.optJSONArray("production_countries")?.optJSONObject(0)?.optString("iso_3166_1")?.takeIf { it.isNotBlank() })
                ?.let { java.util.Locale("", it).getDisplayCountry(java.util.Locale.ENGLISH).takeIf { n -> n.isNotBlank() } },
            language = j.optString("original_language").takeIf { it.isNotBlank() }?.let { java.util.Locale(it).getDisplayLanguage(java.util.Locale.ENGLISH).takeIf { n -> n.isNotBlank() } },
            budget = j.optLong("budget").takeIf { it > 0 }, revenue = j.optLong("revenue").takeIf { it > 0 },
            logos = HashMap<Int, String>().also { m ->
                for (key in listOf("production_companies", "networks")) j.optJSONArray(key)?.let { arr ->
                    for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { o -> poster(o.optString("logo_path"), "w185")?.let { m[o.optInt("id")] = it } }
                }
            },
            originalLanguageCode = origLangCode,
            videos = parsedVideos,
        ).also { info ->
            currentCoroutineContext().ensureActive()
            if (enabled) {
                synchronized(cache) {
                    if (cache[url]?.second === j) {
                        synchronized(infoCache) { infoCache[infoKey] = entryAt to info }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ episodes

    /** One episode of a season as TMDB knows it: its own still, title, synopsis, rating and length */
    class TmdbEpisode(val number: Int, val name: String?, val overview: String?, val still: String?, val rating: Double?, val runtime: Int?)

    /** The episodes of season [season] of series [tvId] by episode number; null when TMDB has no such season */
    suspend fun season(tvId: Int, season: Int): Map<Int, TmdbEpisode>? = withContext(Dispatchers.IO) {
        val arr = json("/tv/$tvId/season/$season")?.optJSONArray("episodes") ?: return@withContext null
        val out = LinkedHashMap<Int, TmdbEpisode>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val n = o.optInt("episode_number", -1).takeIf { it > 0 } ?: continue
            out[n] = TmdbEpisode(
                n, o.optString("name").takeIf { it.isNotBlank() }, o.optString("overview").takeIf { it.isNotBlank() },
                // desktop: w500 (~30 KB vs 300 KB–3 MB for original) is sharp for 250 dp cards up to 150% DPI, and ImageUpgrade scales up to w780 on higher DPI
                poster(o.optString("still_path"), "w500"),
                o.optDouble("vote_average").takeIf { !it.isNaN() && it > 0 }, o.optInt("runtime").takeIf { it > 0 },
            )
        }
        out.takeIf { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ people

    suspend fun person(id: Int): TmdbPersonInfo? = withContext(Dispatchers.IO) {
        val j = json("/person/$id", "append_to_response" to "combined_credits") ?: return@withContext null
        val credits = j.optJSONObject("combined_credits")?.optJSONArray("cast")
        val all = if (credits == null) emptyList() else (0 until credits.length()).map { credits.getJSONObject(it) }
            .filter { it.optString("poster_path").isNotBlank() && it.optString("media_type") in listOf("movie", "tv") }
            .filter { it.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).none { i -> g.getInt(i) in listOf(10767, 10763, 10764) } } != false }
        val known = all.sortedByDescending { it.optDouble("popularity", 0.0) }.mapNotNull { card(it, null) }.distinctBy { it.url }.take(20)
        val filmography = all.sortedByDescending { it.optString("release_date").ifBlank { it.optString("first_air_date") } }.mapNotNull { card(it, null) }.distinctBy { it.url }
        TmdbPersonInfo(
            id = id, name = j.optString("name"), bio = j.optString("biography").takeIf { it.isNotBlank() }, birthday = j.optString("birthday").takeIf { it.isNotBlank() && it != "null" },
            deathday = j.optString("deathday").takeIf { it.isNotBlank() && it != "null" }, place = j.optString("place_of_birth").takeIf { it.isNotBlank() && it != "null" },
            department = j.optString("known_for_department").takeIf { it.isNotBlank() }, image = poster(j.optString("profile_path"), "w500"),
            known = known, credits = filmography,
        )
    }

    // ------------------------------------------------------------------ constants

    val movieGenres = linkedMapOf(
        "Action" to 28, "Adventure" to 12, "Animation" to 16, "Comedy" to 35, "Crime" to 80, "Documentary" to 99, "Drama" to 18, "Family" to 10751,
        "Fantasy" to 14, "History" to 36, "Horror" to 27, "Mystery" to 9648, "Romance" to 10749, "Sci-Fi" to 878, "Thriller" to 53, "War" to 10752, "Western" to 37,
    )
    val tvGenres = linkedMapOf(
        "Action & Adventure" to 10759, "Animation" to 16, "Comedy" to 35, "Crime" to 80, "Documentary" to 99, "Drama" to 18, "Family" to 10751, "Kids" to 10762,
        "Mystery" to 9648, "Reality" to 10764, "Sci-Fi & Fantasy" to 10765, "War & Politics" to 10768, "Western" to 37,
    )
    private val genreNames: Map<Int, String> = (movieGenres.entries + tvGenres.entries).associate { it.value to it.key }

    /** Streaming services (TMDB provider ids) offered as filters on Explore */
    val services = linkedMapOf(
        "Netflix" to 8, "Prime Video" to 119, "Disney+" to 337, "Hotstar" to 122, "Apple TV+" to 350, "Max" to 1899,
        "Hulu" to 15, "Paramount+" to 531, "Crunchyroll" to 283, "Zee5" to 232, "SonyLIV" to 237, "JioCinema" to 220,
    )
}
