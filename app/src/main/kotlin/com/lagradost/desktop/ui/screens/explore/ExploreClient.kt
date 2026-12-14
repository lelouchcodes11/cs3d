package com.lagradost.desktop.ui.screens.explore

import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.tmdb.Tmdb
import com.lagradost.desktop.tmdb.TmdbCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

enum class ExploreKind(val label: String) { Movies("Movies"), Series("TV series"), Anime("Anime") }

/** Global: what the world watches. Local: titles made in the viewer's own country (and, when one is chosen, in one of its languages) */
enum class ExploreScope { Global, Local }

/**
 * [ranked]: the list is an order (a top 10), so its posters get big numbers. [loadPage] gives page 1, 2, 3 ... of the list (an empty page: the end),
 * so "See all" can go on past the first 20 titles of the shelf.
 */
class ExploreRow(
    val title: String,
    val subtitle: String?,
    val ranked: Boolean = false,
    private val peek: () -> List<TmdbCard>? = { null },
    val loadPage: suspend (Int) -> List<TmdbCard>,
) {
    /** Non-blocking in-memory cache peek for instant rendering on tab switches without skeleton flashes. */
    fun peekCached(): List<TmdbCard>? = peek()?.takeIf { it.isNotEmpty() }

    // Hero and shelf mount together. Share their in-flight page without extending
    // the catalog cache lifetime or tying a scrolled-away hero to the shelf.
    private val firstPage = AtomicReference<CompletableDeferred<List<TmdbCard>>?>()

    suspend fun load(): List<TmdbCard> {
        val request = CompletableDeferred<List<TmdbCard>>()
        while (true) {
            val current = firstPage.compareAndExchange(null, request) ?: break
            try {
                return current.await()
            } catch (e: CancellationException) {
                // The owner left the screen. A still-visible consumer can take over.
                currentCoroutineContext().ensureActive()
            }
        }
        val result = runCatching { loadPage(1) }
        firstPage.set(null)
        result.onSuccess { request.complete(it) }.onFailure { request.completeExceptionally(it) }
        return result.getOrThrow()
    }
}

/**
 * Catalogs for the Explore page. TMDB for films and series (trending, in cinemas, top rated, by genre and by streaming service),
 * AniList for anime; Cinemeta (the catalog behind Stremio) answers when TMDB cannot. No account is needed for any of them.
 */
object ExploreClient {
    private const val TTL_MS = 30 * 60_000L
    // the last 60 lists: filter combinations the viewer tried keep their answer for a while, but not for ever
    private val cache = object : java.util.LinkedHashMap<String, Pair<Long, List<TmdbCard>>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<TmdbCard>>>?) = size > 60
    }

    val animeGenres = listOf("Action", "Adventure", "Comedy", "Drama", "Fantasy", "Horror", "Mystery", "Romance", "Sci-Fi", "Slice of Life", "Sports", "Supernatural")

    fun genres(kind: ExploreKind): List<String> = when (kind) {
        ExploreKind.Movies -> Tmdb.movieGenres.keys.toList()
        ExploreKind.Series -> Tmdb.tvGenres.keys.toList()
        ExploreKind.Anime -> animeGenres
    }

    fun hasServices(kind: ExploreKind) = kind != ExploreKind.Anime

    /** The languages offered next to "Local" for a country: ISO 639-1 code to name */
    fun languages(region: String): Map<String, String> = when (region) {
        "IN" -> linkedMapOf("hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu", "ml" to "Malayalam", "kn" to "Kannada", "bn" to "Bengali", "mr" to "Marathi", "pa" to "Punjabi", "en" to "English")
        "JP" -> linkedMapOf("ja" to "Japanese")
        "KR" -> linkedMapOf("ko" to "Korean")
        "FR" -> linkedMapOf("fr" to "French")
        "DE" -> linkedMapOf("de" to "German")
        "ES", "MX" -> linkedMapOf("es" to "Spanish")
        "IT" -> linkedMapOf("it" to "Italian")
        "BR" -> linkedMapOf("pt" to "Portuguese")
        "TR" -> linkedMapOf("tr" to "Turkish")
        "NL" -> linkedMapOf("nl" to "Dutch")
        "PH" -> linkedMapOf("tl" to "Filipino", "en" to "English")
        "SA", "AE" -> linkedMapOf("ar" to "Arabic")
        else -> linkedMapOf()
    }

    /** The name of a country, for the "Local" tab */
    fun countryName(region: String): String = Tmdb.regions[region] ?: java.util.Locale("", region).getDisplayCountry(java.util.Locale.ENGLISH).ifBlank { region }

    /**
     * "Local": titles of the viewer's country. A language that is chosen (Hindi, Tamil ...) is the language the title was made in and replaces the
     * country (a Tamil film from Sri Lanka or Singapore is local to a Tamil viewer); English keeps the country (an English-language film of India,
     * not Hollywood).
     */
    private fun localRows(movie: Boolean, genre: String?, service: String?, language: String?): List<ExploreRow> {
        val region = Tmdb.region
        val country = countryName(region)
        val path = if (movie) "movie" else "tv"
        val genreId = genre?.let { (if (movie) Tmdb.movieGenres else Tmdb.tvGenres)[it] }
        val serviceId = service?.let { Tmdb.services[it] }
        val lang = language?.takeIf { it in languages(region) }
        val label = listOfNotNull(lang?.let { languages(region)[it] }, genre, service?.let { "on $it" }).joinToString(" ").let { if (it.isBlank()) "" else "$it " }
        val today = LocalDate.now()
        val dateGte = if (movie) "primary_release_date.gte" else "first_air_date.gte"
        val dateLte = if (movie) "primary_release_date.lte" else "first_air_date.lte"
        val dateSort = if (movie) "primary_release_date.desc" else "first_air_date.desc"
        fun local(sort: String, vararg extra: Pair<String, String>): Pair<() -> List<TmdbCard>?, suspend (Int) -> List<TmdbCard>> {
            fun paramsFor(page: Int) = buildList {
                add("sort_by" to sort)
                if (lang != null && lang != "en") add("with_original_language" to lang)
                else { add("with_origin_country" to region); if (lang != null) add("with_original_language" to lang) }
                if (genreId != null) add("with_genres" to genreId.toString())
                if (serviceId != null) { add("with_watch_providers" to serviceId.toString()); add("watch_region" to region); add("with_watch_monetization_types" to "flatrate|free|ads") }
                addAll(extra)
                add("page" to page.toString())
            }
            fun keyFor(page: Int) = "tmdb/${if (movie) "m" else "t"}/local/$path/" + paramsFor(page).joinToString("&") { it.first + "=" + it.second }
            val peek: () -> List<TmdbCard>? = { peekCache(keyFor(1)) }
            val loader: suspend (Int) -> List<TmdbCard> = { page ->
                val params = paramsFor(page)
                cached(keyFor(page)) { Tmdb.list("/discover/$path", movie, *params.toTypedArray()) }
            }
            return peek to loader
        }
        val rows = ArrayList<ExploreRow>()
        local("popularity.desc", dateGte to today.minusMonths(if (movie) 6L else 12L).toString(), dateLte to today.toString(), "vote_count.gte" to "3").let { (peek, loader) ->
            rows += ExploreRow("Trending ${label}in $country", "New and popular right now", ranked = genreId == null && serviceId == null, peek = peek, loadPage = loader)
        }
        // in the cinemas of the country (TMDB answers for the region itself); it has no language filter, so it is left out when one is chosen
        if (movie && genreId == null && serviceId == null && lang == null) {
            rows += ExploreRow("In cinemas in $country", "Playing now", peek = { peekCache("tmdb/m/local/$region/nowplaying/1") }) { p ->
                tmdb("local/$region/nowplaying/$p", true) { Tmdb.list("/movie/now_playing", true, "region" to region, "page" to "$p") }
            }
        }
        local("vote_count.desc").let { (peek, loader) ->
            rows += ExploreRow("Most watched ${label}in $country", "All time, by number of votes", peek = peek, loadPage = loader)
        }
        local("vote_average.desc", "vote_count.gte" to (if (lang != null) "150" else "300")).let { (peek, loader) ->
            rows += ExploreRow("Top rated ${label}in $country", "Best scores, with enough votes", peek = peek, loadPage = loader)
        }
        local(dateSort, dateLte to today.toString(), "vote_count.gte" to "2").let { (peek, loader) ->
            rows += ExploreRow("New ${label}in $country", null, peek = peek, loadPage = loader)
        }
        return rows
    }

    fun rows(kind: ExploreKind, genre: String?, service: String?, local: Boolean = false, language: String? = null): List<ExploreRow> {
        if (kind == ExploreKind.Anime) return listOf(
            ExploreRow("Trending", "Rising this week", ranked = genre == null, peek = { peekCache("al/TRENDING_DESC/null/$genre/1") }) { anilist("TRENDING_DESC", null, genre, it) },
            ExploreRow("Airing now", "Episodes coming out", peek = { peekCache("al/POPULARITY_DESC/RELEASING/$genre/1") }) { anilist("POPULARITY_DESC", "RELEASING", genre, it) },
            ExploreRow("Top rated", "Highest scores on AniList", peek = { peekCache("al/SCORE_DESC/null/$genre/1") }) { anilist("SCORE_DESC", null, genre, it) },
            ExploreRow("Upcoming", "Not out yet", peek = { peekCache("al/POPULARITY_DESC/NOT_YET_RELEASED/$genre/1") }) { anilist("POPULARITY_DESC", "NOT_YET_RELEASED", genre, it) },
        )
        val movie = kind == ExploreKind.Movies
        if (local) return localRows(movie, genre, service, language)
        val path = if (movie) "movie" else "tv"
        val genreId = genre?.let { (if (movie) Tmdb.movieGenres else Tmdb.tvGenres)[it] }
        val serviceId = service?.let { Tmdb.services[it] }
        val where = listOfNotNull(genre, service?.let { "on $it" }).joinToString(" ")
        if (genreId == null && serviceId == null) {
            val fallback = if (movie) "movie" else "series"
            val kindTag = if (movie) "m" else "t"
            fun peekList(key: String, backup: String?): () -> List<TmdbCard>? = {
                peekCache("tmdb/$kindTag/$key/1") ?: backup?.let { peekCache("cm/$fallback/$it") }
            }
            // page [p] of a TMDB list; Cinemeta stands in for page 1 only when TMDB cannot answer (it has no pages)
            suspend fun list(key: String, path: String, p: Int, backup: String?, vararg params: Pair<String, String>): List<TmdbCard> =
                tmdb("$key/$p", movie) { Tmdb.list(path, movie, *params, "page" to "$p") }.ifEmpty { if (backup != null && p == 1) cinemeta(fallback, backup) else emptyList() }
            return if (movie) listOf(
                ExploreRow("Trending today", "The most watched films right now", ranked = true, peek = peekList("trending", "top")) { list("trending", "/trending/movie/day", it, "top") },
                ExploreRow("Popular", "What people are watching", peek = peekList("popular", "top")) { list("popular", "/movie/popular", it, "top", "region" to Tmdb.region) },
                ExploreRow("In cinemas", "Playing now", peek = peekList("nowplaying", null)) { list("nowplaying", "/movie/now_playing", it, null, "region" to Tmdb.region) },
                ExploreRow("Coming soon", "Releasing in the next weeks", peek = peekList("upcoming", null)) { list("upcoming", "/movie/upcoming", it, null, "region" to Tmdb.region) },
                ExploreRow("Top rated", "Best of all time", peek = peekList("toprated", "imdbRating")) { list("toprated", "/movie/top_rated", it, "imdbRating") },
            ) else listOf(
                ExploreRow("Trending today", "The most watched series right now", ranked = true, peek = peekList("trending", "top")) { list("trending", "/trending/tv/day", it, "top") },
                ExploreRow("Popular", "What people are watching", peek = peekList("popular", "top")) { list("popular", "/tv/popular", it, "top") },
                ExploreRow("Airing today", "New episodes today", peek = peekList("airing", null)) { list("airing", "/tv/airing_today", it, null) },
                ExploreRow("On the air", "Running this week", peek = peekList("ontheair", null)) { list("ontheair", "/tv/on_the_air", it, null) },
                ExploreRow("Top rated", "Best of all time", peek = peekList("toprated", "imdbRating")) { list("toprated", "/tv/top_rated", it, "imdbRating") },
            )
        }
        val today = LocalDate.now().toString()
        val kindTag = if (movie) "m" else "t"
        fun discover(sort: String, vararg extra: Pair<String, String>): Pair<() -> List<TmdbCard>?, suspend (Int) -> List<TmdbCard>> {
            val peek: () -> List<TmdbCard>? = { peekCache("tmdb/$kindTag/discover/$path/$genre/$service/$sort/1") }
            val loader: suspend (Int) -> List<TmdbCard> = { page ->
                val params = buildList {
                    add("sort_by" to sort)
                    if (genreId != null) add("with_genres" to genreId.toString())
                    if (serviceId != null) { add("with_watch_providers" to serviceId.toString()); add("watch_region" to Tmdb.region); add("with_watch_monetization_types" to "flatrate|free|ads") }
                    addAll(extra)
                    add("page" to page.toString())
                }
                tmdb("discover/$path/$genre/$service/$sort/$page", movie) { Tmdb.list("/discover/$path", movie, *params.toTypedArray()) }
            }
            return peek to loader
        }
        val (pPop, lPop) = discover("popularity.desc")
        val (pTop, lTop) = discover("vote_average.desc", "vote_count.gte" to "300")
        val (pNew, lNew) = discover(if (movie) "primary_release_date.desc" else "first_air_date.desc", (if (movie) "primary_release_date.lte" else "first_air_date.lte") to today, "vote_count.gte" to "20")
        return listOf(
            ExploreRow("Popular $where".trim(), null, peek = pPop, loadPage = lPop),
            ExploreRow("Top rated $where".trim(), null, peek = pTop, loadPage = lTop),
            ExploreRow("New $where".trim(), null, peek = pNew, loadPage = lNew),
        )
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<List<TmdbCard>>>()

    /** Stale-while-revalidate disk cache for AniList and Cinemeta Explore lists so cold starts show shelves immediately. */
    internal object Disk {
        private const val FRESH_MS = 12L * 3_600_000L
        private const val GIVE_UP_MS = 14L * 24 * 3_600_000L
        @Volatile internal var dirOverride: File? = null
        private val writes = java.util.concurrent.atomic.AtomicInteger(0)

        private fun dir(): File = dirOverride ?: File(com.lagradost.desktop.runtime.AndroidRuntime.dataDir, "cache/explore")

        private fun file(key: String): File {
            val hash = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
            return File(dir(), "$hash.json")
        }

        fun read(key: String): Pair<String, Long>? = runCatching {
            val f = file(key)
            if (!f.isFile) return null
            val age = System.currentTimeMillis() - f.lastModified()
            if (age > GIVE_UP_MS) null else f.readText() to age
        }.getOrNull()

        fun isFresh(age: Long): Boolean = age < FRESH_MS

        fun write(key: String, text: String) {
            runCatching {
                val f = file(key)
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, "${f.name}.${Thread.currentThread().threadId()}.${System.nanoTime()}.tmp")
                tmp.writeText(text)
                try {
                    java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    runCatching { java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                        .onFailure { tmp.delete() }
                }
                if (writes.incrementAndGet() % 30 == 0) {
                    val all = f.parentFile?.listFiles { x -> x.name.endsWith(".json") }.orEmpty()
                    if (all.size > 120) all.sortedBy { it.lastModified() }.take(all.size - 100).forEach { it.delete() }
                }
            }
        }
    }

    /** Drops expired entries and trims the Explore memory cache to at most [keep] newest entries. */
    fun trimCache(keep: Int = 8) {
        val now = System.currentTimeMillis()
        val limit = keep.coerceAtLeast(0)
        synchronized(cache) {
            cache.entries.removeIf { now - it.value.first >= TTL_MS }
            val it = cache.entries.iterator()
            while (cache.size > limit && it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    internal fun clearCacheForTest() {
        synchronized(cache) { cache.clear() }
        inFlight.clear()
    }

    private fun peekCache(key: String): List<TmdbCard>? =
        synchronized(cache) { cache[key] }?.takeIf { (at, _) -> System.currentTimeMillis() - at < TTL_MS }?.second

    internal suspend fun cached(key: String, load: suspend () -> List<TmdbCard>): List<TmdbCard> {
        synchronized(cache) { cache[key] }?.let { (at, list) -> if (System.currentTimeMillis() - at < TTL_MS) return list }
        val deferred = inFlight.computeIfAbsent(key) {
            background.async(start = CoroutineStart.LAZY) {
                val list = load()
                ensureActive()
                if (list.isNotEmpty()) synchronized(cache) { cache[key] = System.currentTimeMillis() to list }
                list
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(key, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    internal suspend fun cachedJsonList(
        key: String,
        parse: (String) -> List<TmdbCard>,
        fetch: suspend () -> String,
    ): List<TmdbCard> = cached(key) {
        val fromDisk = withContext(Dispatchers.IO) {
            Disk.read(key)?.let { (text, age) ->
                runCatching { parse(text) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { it to age }
            }
        }
        if (fromDisk != null) {
            val (cards, age) = fromDisk
            if (!Disk.isFresh(age)) {
                background.launch {
                    val freshText = runCatching { withContext(Dispatchers.IO) { fetch() } }.getOrNull() ?: return@launch
                    ensureActive()
                    val freshCards = runCatching { parse(freshText) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@launch
                    Disk.write(key, freshText)
                    synchronized(cache) { cache[key] = System.currentTimeMillis() to freshCards }
                }
            }
            return@cached cards
        }
        withContext(Dispatchers.IO) {
            val text = fetch()
            ensureActive()
            val cards = parse(text)
            if (cards.isNotEmpty()) Disk.write(key, text)
            cards
        }
    }

    private suspend fun tmdb(key: String, movie: Boolean, load: suspend () -> List<TmdbCard>): List<TmdbCard> = cached("tmdb/${if (movie) "m" else "t"}/$key", load)

    private fun parseCinemeta(type: String, body: String): List<TmdbCard> {
        val json = JSONObject(body)
        val metas = json.optJSONArray("metas") ?: return emptyList()
        return buildList {
            for (i in 0 until metas.length()) {
                val m = metas.getJSONObject(i)
                val name = m.optString("name").takeIf { it.isNotBlank() } ?: continue
                val poster = m.optString("poster").takeIf { it.isNotBlank() } ?: continue
                val genres = m.optJSONArray("genre")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
                add(
                    TmdbCard(
                        name = name, url = "cinemeta:" + m.optString("imdb_id", name), type = if (type == "movie") TvType.Movie else TvType.TvSeries,
                        posterUrl = poster, year = m.optString("year").take(4).toIntOrNull(), genres = genres,
                        score = Score.from10(m.optString("imdbRating").toDoubleOrNull()), isMovie = type == "movie",
                    ),
                )
            }
        }
    }

    private suspend fun cinemeta(type: String, sort: String): List<TmdbCard> = cachedJsonList(
        key = "cm/$type/$sort",
        parse = { parseCinemeta(type, it) },
        fetch = { app.get("https://cinemeta-catalogs.strem.io/$sort/catalog/$type/$sort.json", timeout = 20).text },
    )

    private fun parseAnilist(body: String): List<TmdbCard> {
        val json = JSONObject(body)
        val media = json.optJSONObject("data")?.optJSONObject("Page")?.optJSONArray("media") ?: return emptyList()
        return buildList {
            for (i in 0 until media.length()) {
                val m = media.getJSONObject(i)
                val t = m.optJSONObject("title")
                val name = (t?.optString("english")?.takeIf { it.isNotBlank() && it != "null" } ?: t?.optString("romaji"))?.takeIf { it.isNotBlank() } ?: continue
                val cover = m.optJSONObject("coverImage")?.optString("extraLarge")?.takeIf { it.isNotBlank() } ?: continue
                val genres = m.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
                add(
                    TmdbCard(
                        name = name, url = "anilist:" + m.optInt("id"), type = if (m.optString("format") == "MOVIE") TvType.AnimeMovie else TvType.Anime,
                        posterUrl = cover, year = m.optInt("seasonYear").takeIf { it > 0 }, genres = genres,
                        score = Score.from100(m.optInt("averageScore").takeIf { it > 0 }), isMovie = false,
                    ),
                )
            }
        }
    }

    private suspend fun anilist(sort: String, status: String?, genre: String?, page: Int = 1): List<TmdbCard> {
        val filters = buildString {
            append("type: ANIME, isAdult: false, sort: [$sort]")
            if (status != null) append(", status: $status")
            if (genre != null) append(", genre: \"${genre.replace("\"", "")}\"")
        }
        val query = "{ Page(page: $page, perPage: 30) { media($filters) { id title { romaji english } coverImage { extraLarge } averageScore seasonYear genres format } } }"
        return cachedJsonList(
            key = "al/$sort/$status/$genre/$page",
            parse = ::parseAnilist,
            fetch = { app.post("https://graphql.anilist.co", json = mapOf("query" to query), timeout = 20).text },
        )
    }
}
