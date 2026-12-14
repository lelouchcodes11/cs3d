package com.lagradost.desktop.iptv

import android.util.Log
import androidx.compose.runtime.mutableStateListOf
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.allProviders
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.CLEARKEY_UUID
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newDrmExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.desktop.net.PrivateNetworkBlockedException
import com.lagradost.desktop.net.PrivateNetworkHttp
import com.lagradost.desktop.runtime.AndroidRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * TV playlists (IPTV) without an extension: an M3U playlist (an address or a file) or an Xtream Codes login becomes a source of its own. Its
 * channel groups are rows on Home, search finds channels by name, a channel's page says what is on now and next (from the playlist's XMLTV guide)
 * and Play opens it in the app's player with the headers and ClearKey keys the playlist gives. Kept in the app preferences; added and removed in
 * Settings > Extensions and sources > Stremio add-ons, TV playlists and torrents.
 */
data class IptvPlaylist(
    val id: String,
    val name: String,
    /** An M3U address or file path; for Xtream the server address */
    val url: String,
    val user: String? = null,
    val pass: String? = null,
    val enabled: Boolean = true,
) {
    val xtream: Boolean get() = user != null && pass != null

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("url", url).put("enabled", enabled).also { o ->
        user?.let { o.put("user", it) }; pass?.let { o.put("pass", it) }
    }

    companion object {
        fun fromJson(o: JSONObject) = IptvPlaylist(
            o.getString("id"), o.optString("name"), o.getString("url"),
            o.optString("user").takeIf { o.has("user") }, o.optString("pass").takeIf { o.has("pass") }, o.optBoolean("enabled", true),
        )
    }
}

/** One channel of a playlist; [licenseKey]: ClearKey "kid:key" (hex or base64), [licenseUrl]: a ClearKey license server */
data class IptvChannel(
    val name: String,
    val url: String,
    val logo: String?,
    val group: String,
    val tvgId: String?,
    val headers: Map<String, String>,
    val licenseKey: String? = null,
    val licenseUrl: String? = null,
) {
    fun toJson(): String = JSONObject().put("name", name).put("url", url).put("logo", logo ?: "").put("group", group).put("tvg", tvgId ?: "")
        .put("headers", JSONObject(headers)).put("key", licenseKey ?: "").put("license", licenseUrl ?: "").toString()

    companion object {
        fun fromJson(s: String): IptvChannel = JSONObject(s).let { o ->
            val h = o.optJSONObject("headers")
            IptvChannel(
                o.getString("name"), o.getString("url"), o.optString("logo").ifBlank { null }, o.optString("group"), o.optString("tvg").ifBlank { null },
                h?.keys()?.asSequence()?.associateWith { h.getString(it) }.orEmpty(), o.optString("key").ifBlank { null }, o.optString("license").ifBlank { null },
            )
        }
    }
}

object IptvPlaylists {
    private const val TAG = "Iptv"
    private const val PREF = "desktop_iptv_playlists"
    /** Playlist servers often answer only IPTV players */
    const val USER_AGENT = "VLC/3.0.21 LibVLC/3.0.21"

    val playlists = mutableStateListOf<IptvPlaylist>()
    @Volatile private var loaded = false
    private val lock = Mutex()
    private val listLock = Any()

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(AndroidRuntime.context)

    fun load() {
        if (loaded) return
        synchronized(listLock) {
            if (loaded) return
            runCatching {
                val a = JSONArray(prefs().getString(PREF, "[]"))
                playlists.addAll((0 until a.length()).map { IptvPlaylist.fromJson(a.getJSONObject(it)) })
            }.onFailure { Log.w(TAG, "playlists not read: ${it.message}") }
            loaded = true
        }
    }

    private fun save() {
        prefs().edit().putString(PREF, JSONArray(playlists.map { it.toJson() }).toString()).apply()
    }

    fun find(id: String): IptvPlaylist? = synchronized(listLock) { playlists.firstOrNull { it.id == id } }

    /**
     * Adds what was pasted: an M3U address or file, or an Xtream link (`http://host:port/get.php?username=..&password=..`, the form IPTV services
     * hand out). The channels are read once first, so a wrong address says so at once. Returns the playlist and its channel count.
     */
    suspend fun add(input: String, wantedName: String? = null): Result<Pair<IptvPlaylist, Int>> {
        load()
        val text = input.trim()
        if (text.isBlank()) return Result.failure(IllegalArgumentException("Paste a playlist address"))
        val xtream = Regex("""^(https?://[^/?#]+)/(?:get|player_api)\.php\?(.*)$""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            // a password with a bare "%" (pa%ss) threw out of add(): the Add button stayed busy and nothing was said
            val q = m.groupValues[2].split('&').associate { kv -> kv.substringBefore('=') to kv.substringAfter('=', "").let { v -> runCatching { java.net.URLDecoder.decode(v, "UTF-8") }.getOrDefault(v) } }
            val u = q["username"]; val p = q["password"]
            if (u.isNullOrBlank() || p.isNullOrBlank()) null else Triple(m.groupValues[1], u, p)
        }
        val url = xtream?.first ?: text
        synchronized(listLock) {
            if (playlists.any { it.url == url && it.user == xtream?.second }) return Result.failure(IllegalStateException("This playlist is already added"))
        }
        val base = wantedName?.trim()?.ifBlank { null } ?: defaultName(url, xtream != null)
        val probe = IptvPlaylist(java.util.UUID.randomUUID().toString().take(8), base, url, xtream?.second, xtream?.third)
        val channels = runCatching { Channels.fetch(probe) }.getOrElse { return Result.failure(IllegalStateException("That address did not give a playlist: ${it.message}")) }
        if (channels.isEmpty()) {
            Channels.forget(probe.id)
            return Result.failure(IllegalStateException("That playlist has no channels"))
        }
        val p = synchronized(listLock) {
            // Check again after the fetch so a double click or concurrent add cannot append the same playlist twice
            if (playlists.any { it.url == url && it.user == xtream?.second }) {
                Channels.forget(probe.id)
                return Result.failure(IllegalStateException("This playlist is already added"))
            }
            var name = base
            var n = 2
            while (playlists.any { it.name == name } || apis.any { it.name == name }) name = "$base ($n)".also { n++ }
            val added = if (name == probe.name) probe else probe.copy(name = name)
            playlists.add(added)
            save()
            added
        }
        syncProviders()
        return Result.success(p to channels.size)
    }

    private val genericFiles = setOf("index", "playlist", "playlists", "get", "list", "tv", "iptv", "channels", "channel", "live", "m3u", "play", "stream", "streams")

    /**
     * A name for a pasted address: who publishes it and which list it is. Many lists live on one host (every iptv-org list on iptv-org.github.io,
     * every GitHub file on raw.githubusercontent.com), so the host alone named them all alike: "iptv-org · isl" instead of "iptv-org.github.io (2)".
     */
    internal fun defaultName(url: String, xtream: Boolean): String {
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        val host = uri?.host?.removePrefix("www.") ?: return java.io.File(url).nameWithoutExtension.ifBlank { "TV playlist" }
        if (xtream) return host
        val parts = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        val owner = when {
            host.endsWith(".github.io") || host.endsWith(".gitlab.io") -> host.substringBefore('.')
            (host == "raw.githubusercontent.com" || host == "gist.githubusercontent.com") && parts.isNotEmpty() -> parts[0]
            else -> host
        }
        val file = parts.lastOrNull()?.substringBeforeLast('.')?.takeIf { it.length >= 2 && it.lowercase() !in genericFiles }
        return if (file != null) "$owner · $file" else owner
    }

    fun remove(id: String) {
        load()
        val changed = synchronized(listLock) {
            playlists.removeAll { it.id == id }.also { if (it) save() }
        }
        Channels.forget(id)
        if (changed) ioSafe { syncProviders() }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        load()
        val changed = synchronized(listLock) {
            val i = playlists.indexOfFirst { it.id == id }
            if (i < 0) return@synchronized false
            playlists[i] = playlists[i].copy(enabled = enabled)
            save()
            true
        }
        if (changed) ioSafe { syncProviders() }
    }

    /** The playlists that are on, as providers in the engine (again after every change and every load of the extensions) */
    suspend fun syncProviders() {
        load()
        lock.withLock {
            val snapshot = synchronized(listLock) { playlists.toList() }
            allProviders.withLock {
                try {
                    val wanted = snapshot.filter { it.enabled }
                    for (p in wanted) {
                        val existing = allProviders.firstOrNull { it is IptvApi && it.playlistId == p.id }
                        if (existing != null && existing.name == p.name) continue
                        if (existing != null) allProviders.remove(existing)
                        allProviders.add(IptvApi(p.id, p.name))
                    }
                    val keep = wanted.map { it.id }.toSet()
                    allProviders.filter { it is IptvApi && it.playlistId !in keep }.forEach { allProviders.remove(it) }
                    apis = allProviders.distinctBy { it.lang + it.name + it.mainUrl + it::class.qualifiedName }
                    APIHolder.apiMap = null
                } catch (t: Throwable) {
                    Log.w(TAG, "providers not updated: ${t.message}")
                }
            }
        }
    }

    fun start() = ioSafe {
        com.lagradost.cloudstream3.plugins.PluginLoadGate.awaitFirstFrame()
        syncProviders()
    }
}

/** The channels of each playlist (read once per run, again after 6 hours) and their guides */
internal object Channels {
    private const val TTL = 6 * 3_600_000L
    private const val MAX_PLAYLISTS = 8
    private val BARE_STREAM_URL = Regex("^(https?|rtmp|rtsp)://", RegexOption.IGNORE_CASE)
    private val HAS_SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private class Cached(val at: Long, val channels: List<IptvChannel>, val guides: List<String>) {
        val byUrl: Map<String, IptvChannel> by lazy { channels.associateBy { it.url } }
    }
    private val cache = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    fun forget(id: String) {
        cache.remove(id)
        locks.remove(id)
        Guide.forget(id)
    }

    fun trimExpired(now: Long = System.currentTimeMillis()) {
        cache.entries.removeIf { now - it.value.at >= TTL }
        while (cache.size > MAX_PLAYLISTS) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    suspend fun of(p: IptvPlaylist): List<IptvChannel> = cached(p).channels
    suspend fun findByUrl(p: IptvPlaylist, url: String): IptvChannel? = cached(p).byUrl[url]
    suspend fun guides(p: IptvPlaylist): List<String> = cached(p).guides

    private suspend fun cached(p: IptvPlaylist): Cached = locks.getOrPut(p.id) { Mutex() }.withLock {
        cache[p.id]?.takeIf { System.currentTimeMillis() - it.at < TTL }?.let { return it }
        val read = if (p.xtream) xtream(p) else m3u(p)
        // an empty answer is not kept: the next Home load asks again instead of showing nothing for hours
        Cached(System.currentTimeMillis(), read.first, read.second).also {
            if (it.channels.isNotEmpty()) {
                cache[p.id] = it
                trimExpired()
            }
        }
    }

    /** Reads the channels (the check when a playlist is added); kept, so Home does not read them again */
    suspend fun fetch(p: IptvPlaylist): List<IptvChannel> {
        val read = if (p.xtream) xtream(p) else m3u(p)
        cache[p.id] = Cached(System.currentTimeMillis(), read.first, read.second)
        trimExpired()
        return read.first
    }

    private fun openAutoGunzip(raw: InputStream): InputStream {
        val pb = java.io.PushbackInputStream(raw, 2)
        val b0 = pb.read()
        if (b0 < 0) return pb
        val b1 = pb.read()
        if (b1 < 0) {
            pb.unread(b0)
            return pb
        }
        pb.unread(b1)
        pb.unread(b0)
        return if (b0 == 0x1F && b1 == 0x8B) GZIPInputStream(pb) else pb
    }

    private suspend fun m3u(p: IptvPlaylist): Pair<List<IptvChannel>, List<String>> = withContext(Dispatchers.IO) {
        val address = p.url
        if (address.startsWith("http", true)) {
            // an error page (403, 503) read as a playlist gave "no channels", kept for hours
            app.get(address, headers = mapOf("User-Agent" to IptvPlaylists.USER_AGENT), timeout = 60).okhttpResponse.use { r ->
                if (!r.isSuccessful) throw java.io.IOException("The playlist server answered HTTP ${r.code}")
                openAutoGunzip(r.body.byteStream()).bufferedReader(Charsets.UTF_8).use { reader ->
                    parseM3u(reader.lineSequence(), address)
                }
            }
        } else {
            val file = java.io.File(if (address.startsWith("file:", true)) java.net.URI(address).path else address)
            openAutoGunzip(file.inputStream().buffered()).bufferedReader(Charsets.UTF_8).use { reader ->
                parseM3u(reader.lineSequence(), address)
            }
        }
    }

    private val attr = Regex("""([\w-]+)="([^"]*)"""")

    internal fun parseM3u(body: String, address: String? = null): Pair<List<IptvChannel>, List<String>> =
        parseM3u(body.lineSequence(), address)

    internal fun parseM3u(lines: Sequence<String>, address: String? = null): Pair<List<IptvChannel>, List<String>> {
        val base = address?.takeIf { it.startsWith("http", true) }?.let { runCatching { java.net.URI(it.replace(" ", "%20")) }.getOrNull() }
        val out = ArrayList<IptvChannel>()
        val guides = ArrayList<String>()
        val groupPool = HashMap<String, String>()
        var info: String? = null
        val headers = LinkedHashMap<String, String>()
        var key: String? = null
        var licenseUrl: String? = null
        var extGroup: String? = null
        var firstLine = true
        fun reset() { info = null; headers.clear(); key = null; licenseUrl = null; extGroup = null }
        // "User-Agent=..&Referer=.." (the form Kodi reads after "url|" and in inputstream.adaptive.stream_headers)
        fun addHeaders(spec: String) = spec.split('&').forEach { kv ->
            // a lone "%" (User-Agent=.. 100%) made the whole playlist fail to load
            val k = kv.substringBefore('=').trim(); val raw = kv.substringAfter('=', ""); val v = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            if (k.isNotBlank() && v.isNotBlank()) headers[if (k.equals("user-agent", true)) "User-Agent" else if (k.equals("referer", true) || k.equals("referrer", true)) "Referer" else k] = v
        }
        for (raw in lines) {
            val cleaned = if (firstLine) { firstLine = false; raw.removePrefix("\uFEFF") } else raw
            val line = cleaned.trim()
            when {
                line.isEmpty() -> {}
                line.startsWith("#EXTM3U", true) -> attr.findAll(line).filter { it.groupValues[1].lowercase() in setOf("url-tvg", "x-tvg-url", "tvg-url") }
                    .forEach { m -> guides += m.groupValues[2].split(',').map { it.trim() }.filter { PrivateNetworkHttp.isAllowedHttpUrl(it) } }
                // options may come before #EXTINF (the usual JioTV-style lists: #KODIPROP keys and #EXTVLCOPT agents first) or after it: both belong to
                // the next address, so they are cleared only once an address has used them
                line.startsWith("#EXTINF", true) -> info = line
                // the group of the next channel in lists that do not write group-title (they were all put under "Channels")
                line.startsWith("#EXTGRP", true) -> extGroup = line.substringAfter(':', "").trim().ifBlank { null }
                line.startsWith("#EXTVLCOPT", true) -> {
                    val (k, v) = line.substringAfter(':').let { it.substringBefore('=').lowercase() to it.substringAfter('=', "") }
                    when (k) {
                        "http-user-agent" -> headers["User-Agent"] = v
                        "http-referrer", "http-referer" -> headers["Referer"] = v
                        "http-origin" -> headers["Origin"] = v
                        "http-cookie" -> headers["Cookie"] = v
                    }
                }
                line.startsWith("#EXTHTTP", true) -> runCatching {
                    val o = JSONObject(line.substringAfter(':'))
                    // a value that is not text (a number) made the whole line fail, and every header of it was lost
                    for (k in o.keys()) o.opt(k)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
                        ?.let { headers[if (k.equals("cookie", true)) "Cookie" else if (k.equals("user-agent", true)) "User-Agent" else k] = it }
                }
                line.startsWith("#KODIPROP", true) -> {
                    val (k, v) = line.substringAfter(':').let { it.substringBefore('=').lowercase() to it.substringAfter('=', "") }
                    if (k == "inputstream.adaptive.license_key" && v.isNotBlank()) {
                        if (v.startsWith("http", true)) licenseUrl = v.substringBefore('|') else key = v
                    }
                    // the headers the stream needs, Kodi's way: they were dropped and such channels were refused (403)
                    if ((k == "inputstream.adaptive.stream_headers" || k == "inputstream.adaptive.manifest_headers") && v.isNotBlank()) addHeaders(v)
                }
                line.startsWith("#") -> {}
                else -> {
                    // a bare address with no #EXTINF (a plain list of streams) is a channel too: such lists gave "no channels"
                    val i = info ?: if (BARE_STREAM_URL.containsMatchIn(line)) "#EXTINF:-1," else null
                    if (i != null) {
                        // the name follows the first comma after the attributes (a name may hold commas, an attribute value too)
                        // the first comma outside quotes: a quote in the name ("BBC "HD"") no longer hides it
                        val comma = run {
                            var quoted = false
                            var at = -1
                            for (k in i.indices) { val ch = i[k]; if (ch == '"') quoted = !quoted else if (ch == ',' && !quoted) { at = k; break } }
                            if (at < 0) i.indexOf(',') else at // a quote never closed: the first comma, as before
                        }
                        // Single-pass scan for tvg-name, group-title, tvg-logo, tvg-id (avoids 50k LinkedHashMaps + 250k Regex matches)
                        val attrEnd = if (comma < 0) i.length else comma
                        var tvgName: String? = null
                        var groupTitle: String? = null
                        var tvgLogo: String? = null
                        var tvgId: String? = null
                        var pos = 0
                        while (pos < attrEnd) {
                            val eq = i.indexOf('=', pos)
                            if (eq <= 0 || eq >= attrEnd - 1) break
                            if (i[eq + 1] == '"') {
                                val closeQ = i.indexOf('"', eq + 2)
                                if (closeQ < 0 || closeQ >= attrEnd) break
                                var ks = eq - 1
                                while (ks >= pos && (i[ks].isLetterOrDigit() || i[ks] == '-' || i[ks] == '_')) ks--
                                ks++
                                val kLen = eq - ks
                                if (kLen == 8 && i.regionMatches(ks, "tvg-name", 0, 8, ignoreCase = true)) {
                                    tvgName = i.substring(eq + 2, closeQ)
                                } else if (kLen == 11 && i.regionMatches(ks, "group-title", 0, 11, ignoreCase = true)) {
                                    groupTitle = i.substring(eq + 2, closeQ)
                                } else if (kLen == 8 && i.regionMatches(ks, "tvg-logo", 0, 8, ignoreCase = true)) {
                                    tvgLogo = i.substring(eq + 2, closeQ)
                                } else if (kLen == 6 && i.regionMatches(ks, "tvg-id", 0, 6, ignoreCase = true)) {
                                    tvgId = i.substring(eq + 2, closeQ)
                                }
                                pos = closeQ + 1
                            } else {
                                pos = eq + 1
                            }
                        }
                        val title = if (comma < 0) "" else i.substring(comma + 1).trim()
                        // "url|User-Agent=..&Referer=.." (the form Kodi and many players read)
                        // a path without a scheme is relative to the playlist's own address
                        val url = line.substringBefore('|').let { u ->
                            if (base != null && !HAS_SCHEME.containsMatchIn(u)) runCatching { base.resolve(u.replace(" ", "%20")).toString() }.getOrDefault(u) else u
                        }
                        if ('|' in line) addHeaders(line.substringAfter('|'))
                        val name = title.ifBlank { tvgName.orEmpty() }.ifBlank { "Channel ${out.size + 1}" }
                        val rawGroup = groupTitle?.ifBlank { null } ?: extGroup ?: "Channels"
                        val group = groupPool.getOrPut(rawGroup) { rawGroup }
                        val chHeaders = if (headers.isEmpty()) emptyMap() else headers.toMap()
                        out += IptvChannel(name, url, tvgLogo?.ifBlank { null }, group, tvgId?.ifBlank { null }, chHeaders, key, licenseUrl)
                    }
                    reset()
                }
            }
        }
        return out to guides.distinct()
    }

    /** Xtream Codes: the live categories and streams from player_api.php; the guide is its xmltv.php */
    private suspend fun xtream(p: IptvPlaylist): Pair<List<IptvChannel>, List<String>> = withContext(Dispatchers.IO) {
        val base = p.url.trimEnd('/')
        val auth = "username=${java.net.URLEncoder.encode(p.user!!, "UTF-8")}&password=${java.net.URLEncoder.encode(p.pass!!, "UTF-8")}"
        val ua = mapOf("User-Agent" to IptvPlaylists.USER_AGENT)
        // (in a path a space is %20: URLEncoder's "+" stayed a plus, and a user name with a space got channels that never played)
        val user = java.net.URLEncoder.encode(p.user!!, "UTF-8").replace("+", "%20")
        val pass = java.net.URLEncoder.encode(p.pass!!, "UTF-8").replace("+", "%20")
        val (catName, rawStreams) = kotlinx.coroutines.coroutineScope {
            val catsDeferred = async {
                runCatching {
                    val map = HashMap<String, String>()
                    val groupPool = HashMap<String, String>()
                    app.get("$base/player_api.php?$auth&action=get_live_categories", headers = ua, timeout = 60).okhttpResponse.use { resp ->
                        com.lagradost.cloudstream3.mapper.factory.createParser(resp.body.byteStream()).use { jp ->
                            if (jp.nextToken() == com.fasterxml.jackson.core.JsonToken.START_ARRAY) {
                                while (jp.nextToken() == com.fasterxml.jackson.core.JsonToken.START_OBJECT) {
                                    var cid = ""; var cname = ""
                                    while (jp.nextToken() != com.fasterxml.jackson.core.JsonToken.END_OBJECT) {
                                        val field = jp.currentName
                                        jp.nextToken()
                                        when (field) {
                                            "category_id" -> cid = jp.valueAsString.orEmpty()
                                            "category_name" -> cname = jp.valueAsString.orEmpty()
                                            else -> jp.skipChildren()
                                        }
                                    }
                                    if (cid.isNotEmpty()) map[cid] = groupPool.getOrPut(cname) { cname }
                                }
                            }
                        }
                    }
                    map
                }.getOrDefault(emptyMap())
            }
            // Stream get_live_streams directly via Jackson JsonParser instead of materializing a 200+ MB JSONArray DOM.
            val streamsDeferred = async {
                val parsed = ArrayList<Array<String?>>()
                app.get("$base/player_api.php?$auth&action=get_live_streams", headers = ua, timeout = 90).okhttpResponse.use { resp ->
                    com.lagradost.cloudstream3.mapper.factory.createParser(resp.body.byteStream()).use { jp ->
                        if (jp.nextToken() != com.fasterxml.jackson.core.JsonToken.START_ARRAY) {
                            throw IllegalStateException("the login was refused")
                        }
                        while (jp.nextToken() == com.fasterxml.jackson.core.JsonToken.START_OBJECT) {
                            var name = ""; var streamId = ""; var icon = ""; var catId = ""; var epgId = ""
                            while (jp.nextToken() != com.fasterxml.jackson.core.JsonToken.END_OBJECT) {
                                val field = jp.currentName
                                jp.nextToken()
                                when (field) {
                                    "name" -> name = jp.valueAsString.orEmpty()
                                    "stream_id" -> streamId = jp.valueAsString.orEmpty()
                                    "stream_icon" -> icon = jp.valueAsString.orEmpty()
                                    "category_id" -> catId = jp.valueAsString.orEmpty()
                                    "epg_channel_id" -> epgId = jp.valueAsString.orEmpty()
                                    else -> jp.skipChildren()
                                }
                            }
                            parsed.add(arrayOf(name, streamId, icon, catId, epgId))
                        }
                    }
                }
                parsed
            }
            catsDeferred.await() to streamsDeferred.await()
        }
        val list = ArrayList<IptvChannel>(rawStreams.size)
        for (row in rawStreams) {
            val name = row[0]!!.trim().ifBlank { "Channel" }
            val streamId = row[1]!!
            val icon = row[2]!!.takeIf { it.startsWith("http") }
            val group = catName[row[3]!!]?.ifBlank { null } ?: "Channels"
            val epgId = row[4]!!.ifBlank { null }
            list += IptvChannel(name, "$base/live/$user/$pass/$streamId.m3u8", icon, group, epgId, ua)
        }
        list to listOf("$base/xmltv.php?$auth")
    }
}

/** What is on: the XMLTV guides of a playlist, read when a channel's page is first opened (not for Home), from 2 hours ago to a day ahead */
internal object Guide {
    internal const val MAX_GUIDE_BYTES = 32L shl 20
    internal const val MAX_GUIDE_UNCOMPRESSED_BYTES = 64L shl 20

    class Show(val start: Long, val stop: Long, val title: String, val desc: String?)
    internal class Loaded(val at: Long, val byId: Map<String, List<Show>>, val idByName: Map<String, String>)
    private val cache = ConcurrentHashMap<String, Loaded>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val client by lazy {
        val base = app.baseClient
        PrivateNetworkHttp.guard(
            base.newBuilder().callTimeout(90, TimeUnit.SECONDS),
            base.dns,
        ).build()
    }

    private const val GUIDE_TTL = 6 * 3_600_000L
    private const val MAX_GUIDES = 6

    fun forget(id: String) {
        cache.remove(id)
        locks.remove(id)
    }

    fun trimExpired(now: Long = System.currentTimeMillis()) {
        cache.entries.removeIf { now - it.value.at >= GUIDE_TTL }
        while (cache.size > MAX_GUIDES) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    /** Evicts oldest cached EPG guides down to [keep] entries to reclaim RAM while minimized. */
    fun trimTo(keep: Int) {
        val target = keep.coerceAtLeast(0)
        if (target == 0) {
            cache.clear()
            return
        }
        while (cache.size > target) {
            val oldest = cache.entries.minByOrNull { it.value.at } ?: break
            cache.remove(oldest.key, oldest.value)
        }
    }

    private val NORM_QUALITY = Regex("""\b(hd|fhd|uhd|4k|sd|hevc)\b""")
    private fun norm(s: String) = s.lowercase().replace(NORM_QUALITY, "").filter { it.isLetterOrDigit() }

    private fun sameOriginXtreamUrl(p: IptvPlaylist, url: String): HttpUrl? {
        if (!p.xtream) return null
        val base = p.url.trim().toHttpUrlOrNull() ?: return null
        val target = url.trim().toHttpUrlOrNull() ?: return null
        if ((base.scheme != "http" && base.scheme != "https") || base.scheme != target.scheme) return null
        if (!base.host.equals(target.host, ignoreCase = true) || base.port != target.port) return null
        return target
    }

    private fun sameOriginXtreamClient(origin: HttpUrl): OkHttpClient {
        val base = app.baseClient
        return base.newBuilder()
            .callTimeout(90, TimeUnit.SECONDS)
            .addNetworkInterceptor(Interceptor { chain ->
                val req = chain.request()
                val resp = chain.proceed(req)
                if (resp.isRedirect) {
                    val location = resp.header("Location")
                    val target = location?.takeIf { it.isNotBlank() }?.let { req.url.resolve(it) }
                    if (
                        target == null ||
                        target.scheme != origin.scheme ||
                        !target.host.equals(origin.host, ignoreCase = true) ||
                        target.port != origin.port
                    ) {
                        resp.close()
                        throw PrivateNetworkBlockedException("Blocked cross-origin redirect from LAN Xtream guide")
                    }
                }
                resp
            })
            .build()
    }

    internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("Guide response exceeds size limit ($maxBytes bytes)")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var readTotal = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) advance(1L)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(n: Long) {
            readTotal += n
            if (readTotal > maxBytes) throw IOException("Uncompressed guide exceeds size limit ($maxBytes bytes)")
        }

        override fun close() {
            delegate.close()
        }
    }

    suspend fun shows(p: IptvPlaylist, c: IptvChannel): List<Show> {
        val g = locks.getOrPut(p.id) { Mutex() }.withLock {
            cache[p.id]?.takeIf { System.currentTimeMillis() - it.at < 6 * 3_600_000L } ?: read(p).let { l ->
                // a guide that could not be read (all downloads failed) is asked again in 10 minutes, not in 6 hours
                if (l.byId.isEmpty()) Loaded(System.currentTimeMillis() - 6 * 3_600_000L + 10 * 60_000L, l.byId, l.idByName) else l
            }.also {
                cache[p.id] = it
                trimExpired()
            }
        }
        val id = c.tvgId?.takeIf { g.byId.containsKey(it) } ?: g.idByName[norm(c.name)] ?: return emptyList()
        return g.byId[id].orEmpty()
    }

    internal suspend fun read(
        p: IptvPlaylist,
        maxRawBytes: Long = MAX_GUIDE_BYTES,
        maxUncompressedBytes: Long = MAX_GUIDE_UNCOMPRESSED_BYTES,
    ): Loaded {
        val channels = runCatching { Channels.of(p) }.getOrDefault(emptyList())
        val wantedIds = if (channels.isNotEmpty()) channels.mapNotNullTo(HashSet()) { it.tvgId } else null
        val wantedNormNames = if (channels.isNotEmpty()) channels.mapTo(HashSet()) { norm(it.name) } else null
        return readFromUrls(p, Channels.guides(p), maxRawBytes, maxUncompressedBytes, wantedIds, wantedNormNames)
    }

    internal suspend fun readFromUrls(
        p: IptvPlaylist,
        urls: List<String>,
        maxRawBytes: Long = MAX_GUIDE_BYTES,
        maxUncompressedBytes: Long = MAX_GUIDE_UNCOMPRESSED_BYTES,
        wantedIds: Set<String>? = null,
        wantedNormNames: Set<String>? = null,
    ): Loaded = withContext(Dispatchers.IO) {
        val byId = HashMap<String, MutableList<Show>>()
        val idByName = HashMap<String, String>()
        val zoneCache = HashMap<String, java.time.ZoneOffset>(8)
        val from = System.currentTimeMillis() - 2 * 3_600_000L
        val to = System.currentTimeMillis() + 24 * 3_600_000L
        val filtering = wantedIds != null && wantedNormNames != null
        for (url in urls.take(3)) runCatching {
            val (fetchClient, targetUrl) = if (PrivateNetworkHttp.isAllowedHttpUrl(url)) {
                client to PrivateNetworkHttp.requireAllowedHttpUrl(url)
            } else {
                val lanXtream = sameOriginXtreamUrl(p, url)
                    ?: throw PrivateNetworkBlockedException("Blocked private-network guide URL")
                sameOriginXtreamClient(lanXtream) to lanXtream
            }
            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", IptvPlaylists.USER_AGENT)
                .build()
            val guideById = HashMap<String, MutableList<Show>>()
            val guideIdByName = HashMap<String, String>()
            val matchedIds = if (filtering) HashSet<String>() else null
            fetchClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("Guide server answered HTTP ${response.code}")
                val body = response.body
                val declaredLength = body.contentLength()
                if (declaredLength > maxRawBytes) {
                    throw IOException("Guide response exceeds size limit ($declaredLength > $maxRawBytes)")
                }
                val boundedRaw = BoundedInputStream(body.byteStream(), maxRawBytes)
                val pb = java.io.PushbackInputStream(boundedRaw, 2)
                val b0 = pb.read()
                val rawStream: InputStream = if (b0 < 0) {
                    pb
                } else {
                    val b1 = pb.read()
                    if (b1 < 0) {
                        pb.unread(b0)
                        pb
                    } else {
                        pb.unread(b1)
                        pb.unread(b0)
                        if (b0 == 0x1F && b1 == 0x8B) GZIPInputStream(pb) else pb
                    }
                }
                BoundedInputStream(rawStream, maxUncompressedBytes).use { input ->
                    val f = javax.xml.stream.XMLInputFactory.newFactory().apply {
                        setProperty(javax.xml.stream.XMLInputFactory.SUPPORT_DTD, false)
                        setProperty(javax.xml.stream.XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
                    }
                    val r = f.createXMLStreamReader(input)
                    try {
                        var channelId: String? = null
                        var start = 0L; var stop = 0L; var title: String? = null; var desc: String? = null
                        var inProgramme = false
                        var wantProgramme = false
                        while (r.hasNext()) {
                            when (r.next()) {
                                javax.xml.stream.XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                                    "channel" -> channelId = r.getAttributeValue(null, "id")
                                    "display-name" -> if (!inProgramme) channelId?.let { id ->
                                        runCatching { r.elementText }.getOrNull()?.let { rawName ->
                                            val n = norm(rawName)
                                            if (!filtering || n in wantedNormNames!! || id in wantedIds!!) {
                                                guideIdByName.putIfAbsent(n, id)
                                                matchedIds?.add(id)
                                            }
                                        }
                                    }
                                    "programme" -> {
                                        inProgramme = true
                                        channelId = r.getAttributeValue(null, "channel")
                                        val chMatch = channelId != null && (!filtering || channelId in wantedIds!! || channelId in matchedIds!!)
                                        if (chMatch) {
                                            start = time(r.getAttributeValue(null, "start"), zoneCache)
                                            stop = time(r.getAttributeValue(null, "stop"), zoneCache)
                                            wantProgramme = stop > from && start < to
                                        } else {
                                            wantProgramme = false
                                        }
                                        title = null; desc = null
                                    }
                                    "title" -> if (inProgramme && wantProgramme && title == null) title = runCatching { r.elementText }.getOrNull()
                                    "desc" -> if (inProgramme && wantProgramme && desc == null) desc = runCatching { r.elementText }.getOrNull()
                                }
                                javax.xml.stream.XMLStreamConstants.END_ELEMENT -> if (r.localName == "programme") {
                                    val id = channelId
                                    if (wantProgramme && id != null && title != null) guideById.getOrPut(id) { ArrayList() } += Show(start, stop, title!!, desc)
                                    inProgramme = false
                                    wantProgramme = false
                                }
                            }
                        }
                    } finally {
                        runCatching { r.close() }
                    }
                }
            }
            for ((id, list) in guideById) byId.getOrPut(id) { ArrayList() }.addAll(list)
            for ((name, id) in guideIdByName) idByName.putIfAbsent(name, id)
        }
        byId.values.forEach { it.sortBy { s -> s.start } }
        Loaded(System.currentTimeMillis(), byId, idByName)
    }

    /** "20261029190000 +0100" -> epoch ms (direct digit parse + memoized timezone offset across 400k+ EPG entries) */
    private fun time(s: String?, zoneCache: MutableMap<String, java.time.ZoneOffset>): Long = runCatching {
        val t = s?.trim() ?: return@runCatching 0L
        var digitLen = 0
        while (digitLen < t.length && digitLen < 14 && t[digitLen] in '0'..'9') digitLen++
        if (digitLen < 12) return@runCatching 0L
        fun d2(off: Int): Int = (t[off] - '0') * 10 + (t[off + 1] - '0')
        val year = d2(0) * 100 + d2(2)
        val month = d2(4)
        val day = d2(6)
        val hour = d2(8)
        val minute = d2(10)
        val second = if (digitLen >= 14) d2(12) else 0
        val local = java.time.LocalDateTime.of(year, month, day, hour, minute, second)
        val zoneStr = if (digitLen < t.length) t.substring(digitLen).trim() else ""
        val zone = if (zoneStr.isNotEmpty()) zoneCache.getOrPut(zoneStr) { offset(zoneStr) } else java.time.ZoneOffset.UTC
        local.toInstant(zone).toEpochMilli()
    }.getOrDefault(0L)

    /**
     * "+0100", "+01:00", "+01", "Z", "UTC". Only "+HHMM" was read: a guide written with "+05:30" or "Z" gave every programme the time 0, and all
     * of them were dropped as long over
     */
    private fun offset(z: String): java.time.ZoneOffset {
        val s = z.uppercase()
        if (s == "Z" || s == "UTC" || s == "GMT") return java.time.ZoneOffset.UTC
        val sign = when (s.firstOrNull()) { '-' -> -1; '+' -> 1; else -> return java.time.ZoneOffset.UTC }
        val d = s.drop(1).filter { it in '0'..'9' }
        val hours = d.take(2).toIntOrNull() ?: 0
        val minutes = d.drop(2).take(2).toIntOrNull() ?: 0
        return java.time.ZoneOffset.ofHoursMinutes(sign * hours, sign * minutes)
    }
}

private val HH_MM_FORMATTER: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm")

/** One playlist as a provider of the app */
class IptvApi(val playlistId: String, displayName: String) : MainAPI() {
    override var name: String = displayName
    override var mainUrl: String = "iptv://$playlistId"
    override var lang: String = "en"
    override var canBeOverridden: Boolean = false
    override val hasMainPage: Boolean = true
    override val hasQuickSearch: Boolean = false
    override val hasDownloadSupport: Boolean = false
    override val supportedTypes: Set<TvType> = setOf(TvType.Live)
    override val mainPage: List<MainPageData> = listOf(MainPageData("Channels", "all", false))

    private fun playlist() = IptvPlaylists.find(playlistId) ?: throw com.lagradost.cloudstream3.ErrorLoadingException("This playlist was removed")

    private fun card(c: IptvChannel): SearchResponse = newLiveSearchResponse(c.name, c.url, TvType.Live, false) { posterUrl = c.logo }

    /** Every group of the playlist is a row (in the playlist's order); Customise Home hides or moves them like any rows */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null
        val groups = Channels.of(playlist()).groupBy { it.group }
        return newHomePageResponse(groups.map { (g, list) -> HomePageList(g, list.map { card(it) }, isHorizontalImages = true) }, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return Channels.of(playlist()).asSequence()
            .filter { it.name.contains(q, ignoreCase = true) || it.group.contains(q, ignoreCase = true) }
            .take(200)
            .map { card(it) }
            .toList()
    }

    override suspend fun load(url: String): LoadResponse {
        val p = playlist()
        val c = Channels.findByUrl(p, url) ?: IptvChannel(url.substringAfterLast('/').substringBefore('?'), url, null, "", null, emptyMap())
        val now = System.currentTimeMillis()
        val shows = runCatching { Guide.shows(p, c) }.getOrDefault(emptyList()).filter { it.stop > now }
        val clock = HH_MM_FORMATTER.withZone(java.time.ZoneId.systemDefault())
        fun at(ms: Long) = clock.format(java.time.Instant.ofEpochMilli(ms))
        val plot = shows.take(4).mapIndexed { i, s ->
            (if (i == 0 && s.start <= now) "Now" else at(s.start)) + " · " + s.title + (if (i == 0 && s.start <= now) " (until ${at(s.stop)})" else "") +
                (if (i == 0) s.desc?.takeIf { it.isNotBlank() }?.let { "\n" + it.take(300) }.orEmpty() else "")
        }.joinToString("\n").ifBlank { null }
        return newLiveStreamLoadResponse(c.name, c.url, c.toJson()) {
            posterUrl = c.logo
            // the group is already the tag: as the plot too it showed twice ("General" under "General")
            this.plot = plot
            tags = listOfNotNull(c.group.takeIf { it.isNotBlank() })
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val c = runCatching { IptvChannel.fromJson(data) }.getOrNull() ?: return false
        val lower = c.url.lowercase().substringBefore('?')
        val type = when {
            lower.endsWith(".mpd") || "/dash/" in lower || "format=mpd" in c.url -> ExtractorLinkType.DASH
            lower.endsWith(".m3u8") || ".m3u8" in lower || "/hls/" in lower -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }
        val referer = c.headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
        // "kid:key" (hex) or Kodi's JSON form {"keys":[{"kty":"oct","kid":"..","k":".."}]} (base64url; the player reads both)
        val keyParts = c.licenseKey?.trim()?.let { k ->
            if (k.startsWith("{")) runCatching { JSONObject(k).getJSONArray("keys").getJSONObject(0).let { listOf(it.getString("kid"), it.getString("k")) } }.getOrNull()
            else k.substringBefore(',').takeIf { ':' in it }?.split(':')
        }
        if (keyParts != null || c.licenseUrl != null) {
            callback(newDrmExtractorLink(name, c.name, c.url, type, CLEARKEY_UUID) {
                this.referer = referer; headers = c.headers
                if (keyParts != null) { kid = keyParts[0].trim(); key = keyParts[1].trim() }
                licenseUrl = c.licenseUrl
            })
        } else {
            callback(newExtractorLink(name, c.name, c.url, type) { this.referer = referer; headers = c.headers })
        }
        return true
    }
}
