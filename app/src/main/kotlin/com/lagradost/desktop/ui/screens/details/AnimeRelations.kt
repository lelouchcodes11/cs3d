package com.lagradost.desktop.ui.screens.details

import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.desktop.net.ServiceOutage
import com.lagradost.desktop.tmdb.TmdbCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** One title related to an anime (its prequel, sequel, side story ...), as a card that opens a search for it in the extensions */
class RelatedTitle(val label: String, val detail: String, val card: TmdbCard, val order: Int)

/**
 * Prequels, sequels, side stories, spin-offs and recommendations of an anime, from AniList (public GraphQL, no key). The AniList id comes
 * from the extension's page (AniList or MyAnimeList id) when it has one; otherwise AniList is searched by the title.
 */
object AnimeRelations {
    data class Details(
        val relations: List<RelatedTitle> = emptyList(),
        val recommendations: List<RelatedTitle> = emptyList(),
    )

    internal const val MAX_CACHE_ENTRIES = 100
    internal const val CACHE_TTL_MS = 30L * 60 * 1000

    private val cache = object : java.util.LinkedHashMap<String, Pair<Long, Details>>(MAX_CACHE_ENTRIES + 16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Details>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Details>>()

    /** The relation types worth showing, in the order they are listed */
    private val labels = linkedMapOf(
        "PREQUEL" to "Prequel", "PARENT" to "Parent story", "SEQUEL" to "Sequel", "SIDE_STORY" to "Side story", "SPIN_OFF" to "Spin-off",
        "ALTERNATIVE" to "Alternative version", "SUMMARY" to "Summary", "COMPILATION" to "Compilation", "CONTAINS" to "Contains", "OTHER" to "Related",
    )

    private val formats = mapOf("TV" to "TV", "TV_SHORT" to "TV short", "MOVIE" to "Movie", "SPECIAL" to "Special", "OVA" to "OVA", "ONA" to "ONA", "MUSIC" to "Music")

    private val bracketNoiseRegex = Regex("""\s*[\(\[][^)\]]*[\)\]]""")
    private val langSuffixRegex = Regex("""\s+(dub|sub|dubbed|subbed|hindi|english)\b.*$""", RegexOption.IGNORE_CASE)

    /** "Name (Dub)", "Name [1080p]", "Name (2019)" -> "Name": the words an extension adds do not exist on AniList */
    private fun clean(title: String): String =
        title.replace(bracketNoiseRegex, " ").replace(langSuffixRegex, "").trim().ifEmpty { title }

    suspend fun loadAll(title: String, syncData: Map<String, String>): Details {
        val aniId = syncData["anilist"]?.toIntOrNull()
        val malId = syncData["mal"]?.toIntOrNull()
        val key = when {
            aniId != null -> "id:$aniId"
            malId != null -> "mal:$malId"
            else -> "q:" + clean(title).lowercase()
        }
        val now = System.currentTimeMillis()
        synchronized(cache) {
            cache[key]?.let { (at, value) ->
                if (now - at < CACHE_TTL_MS) return value
                cache.remove(key)
            }
        }
        val args = when {
            aniId != null -> "id: $aniId"
            malId != null -> "idMal: $malId"
            else -> "search: \$search"
        }
        val query = (if (aniId == null && malId == null) "query(\$search: String)" else "query") +
            "{ Media($args, type: ANIME) { id " +
            "relations { edges { relationType(version: 2) node { id type format status seasonYear title { romaji english } coverImage { extraLarge large } averageScore genres } } } " +
            "recommendations(sort: RATING_DESC, perPage: 18) { nodes { rating mediaRecommendation { id type format seasonYear title { romaji english } coverImage { extraLarge large } averageScore genres } } } " +
            "} }"
        val body = mutableMapOf<String, Any>("query" to query)
        if (aniId == null && malId == null) body["variables"] = mapOf("search" to clean(title))

        val deferred = inFlight.computeIfAbsent(key) {
            background.async(start = CoroutineStart.LAZY) {
                val res = app.post("https://graphql.anilist.co", json = body, timeout = 20)
                val text = res.text
                val json = runCatching { JSONObject(text) }.getOrNull()
                if (json != null) {
                    ServiceOutage.requireData("AniList", json)
                }
                if (res.code !in 200..299) {
                    val why = ServiceOutage.reason("AniList", res.code, text)
                        ?: "AniList returned HTTP ${res.code}"
                    throw IllegalStateException(why)
                }
                if (json == null || !json.has("data") || json.isNull("data")) {
                    throw IllegalStateException("AniList returned no data")
                }
                val details = parseDetails(json)
                synchronized(cache) { cache[key] = System.currentTimeMillis() to details }
                details
            }.also { d ->
                d.invokeOnCompletion { inFlight.remove(key, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    private fun parseDetails(json: JSONObject): Details {
        val media = json.optJSONObject("data")?.optJSONObject("Media")
        val edges = media?.optJSONObject("relations")?.optJSONArray("edges")
        val relations = buildList {
            if (edges != null) for (i in 0 until edges.length()) {
                val e = edges.getJSONObject(i)
                val node = e.optJSONObject("node") ?: continue
                if (node.optString("type") != "ANIME") continue
                val type = e.optString("relationType")
                val label = labels[type] ?: continue
                val t = node.optJSONObject("title")
                val name = (t?.optString("english")?.takeIf { it.isNotBlank() && it != "null" } ?: t?.optString("romaji"))?.takeIf { it.isNotBlank() } ?: continue
                val cover = node.optJSONObject("coverImage")?.let { it.optString("extraLarge").takeIf { s -> s.isNotBlank() } ?: it.optString("large") }?.takeIf { it.isNotBlank() }
                val format = formats[node.optString("format")]
                val year = node.optInt("seasonYear").takeIf { it > 0 }
                val genres = node.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
                add(
                    RelatedTitle(
                        label, listOfNotNull(label, format, year?.toString()).joinToString(" · "),
                        TmdbCard(
                            name = name, url = "anilist:" + node.optInt("id"), type = if (node.optString("format") == "MOVIE") TvType.AnimeMovie else TvType.Anime,
                            posterUrl = cover, year = year, genres = genres, score = Score.from100(node.optInt("averageScore").takeIf { it > 0 }), isMovie = false,
                        ),
                        labels.keys.indexOf(type),
                    ),
                )
            }
        }.sortedBy { it.order }

        val nodes = media?.optJSONObject("recommendations")?.optJSONArray("nodes")
        val recommendations = buildList {
            if (nodes != null) for (i in 0 until nodes.length()) {
                val n = nodes.getJSONObject(i)
                val rating = n.optInt("rating")
                if (rating < 1) continue
                val node = n.optJSONObject("mediaRecommendation") ?: continue
                if (node.optString("type") != "ANIME") continue
                val t = node.optJSONObject("title")
                val name = (t?.optString("english")?.takeIf { it.isNotBlank() && it != "null" } ?: t?.optString("romaji"))?.takeIf { it.isNotBlank() } ?: continue
                val cover = node.optJSONObject("coverImage")?.let { it.optString("extraLarge").takeIf { s -> s.isNotBlank() } ?: it.optString("large") }?.takeIf { it.isNotBlank() }
                val format = formats[node.optString("format")]
                val year = node.optInt("seasonYear").takeIf { it > 0 }
                val genres = node.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getString(it) } }.orEmpty()
                add(
                    RelatedTitle(
                        "$rating liked this", listOfNotNull(format, year?.toString(), "$rating liked this").joinToString(" · "),
                        TmdbCard(
                            name = name, url = "anilist:" + node.optInt("id"), type = if (node.optString("format") == "MOVIE") TvType.AnimeMovie else TvType.Anime,
                            posterUrl = cover, year = year, genres = genres, score = Score.from100(node.optInt("averageScore").takeIf { it > 0 }), isMovie = false,
                        ),
                        node.optInt("id"),
                    ),
                )
            }
        }
        return Details(relations = relations, recommendations = recommendations)
    }

    suspend fun load(title: String, syncData: Map<String, String>): List<RelatedTitle> =
        loadAll(title, syncData).relations

    /** "Users who liked this also liked ...": AniList's recommendations of the title, the best rated first. [RelatedTitle.order] holds the AniList id */
    suspend fun recommendations(title: String, syncData: Map<String, String>): List<RelatedTitle> =
        loadAll(title, syncData).recommendations

    internal fun clearCacheForTest() {
        synchronized(cache) { cache.clear() }
        inFlight.clear()
    }

    /** One click: the title goes on the Planning list of AniList (needs the account; false when there is none or it failed) */
    suspend fun addToPlanning(anilistId: Int): Boolean {
        val repo = com.lagradost.cloudstream3.syncproviders.AccountManager.syncApis.firstOrNull { it.idPrefix == "anilist" } ?: return false
        val status = com.lagradost.cloudstream3.syncproviders.SyncAPI.SyncStatus(com.lagradost.cloudstream3.ui.SyncWatchType.PLANTOWATCH, null, null)
        return repo.updateStatus(anilistId.toString(), status).getOrNull() == true
    }
}
