package com.lagradost.desktop.ui.screens.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import com.lagradost.desktop.ui.fluent.tabletVerticalScroll as verticalScroll
import androidx.compose.runtime.Composable
import kotlinx.coroutines.async
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.ui.fluent.ButtonKind
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.IconButton
import com.lagradost.desktop.ui.fluent.Icons
import com.lagradost.desktop.ui.fluent.Overlays
import com.lagradost.desktop.ui.fluent.ToggleSwitch

/**
 * Which rows of a provider's Home page are shown and in what order (Settings are per provider: each one names its rows its own way).
 * Kept as two small preference strings per provider; a row the provider adds later is shown at the end.
 */
object HomeLayout {
    private const val SEP = "\u0001"
    private var version by mutableIntStateOf(0)
    // Cache parsed preference lists in memory keyed by (key, rawString) so Home recompositions skip split/toSet churn.
    private val listCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<String>>>()
    private val setCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Set<String>>>()

    private fun prefs() = androidx.preference.PreferenceManager.getDefaultSharedPreferences(com.lagradost.desktop.runtime.AndroidRuntime.context)
    private fun read(key: String): List<String> = runCatching {
        val raw = prefs().getString(key, "").orEmpty()
        listCache[key]?.let { if (it.first == raw) return@runCatching it.second }
        val parsed = if (raw.isEmpty()) emptyList() else raw.split(SEP).filter { it.isNotEmpty() }
        listCache[key] = raw to parsed
        parsed
    }.getOrDefault(emptyList())
    private fun readSet(key: String): Set<String> = runCatching {
        val raw = prefs().getString(key, "").orEmpty()
        setCache[key]?.let { if (it.first == raw) return@runCatching it.second }
        val parsed = if (raw.isEmpty()) emptySet() else raw.split(SEP).filter { it.isNotEmpty() }.toSet()
        setCache[key] = raw to parsed
        parsed
    }.getOrDefault(emptySet())
    private fun write(key: String, list: List<String>) {
        val raw = list.joinToString(SEP)
        runCatching { prefs().edit().putString(key, raw).apply() }
        listCache[key] = raw to list
        setCache[key] = raw to list.toSet()
        version++
    }

    fun hidden(api: String): Set<String> { version; return readSet("desktop_home_hidden/$api") }
    fun order(api: String): List<String> { version; return read("desktop_home_order/$api") }

    fun save(api: String, order: List<String>, hidden: Set<String>) {
        write("desktop_home_order/$api", order)
        write("desktop_home_hidden/$api", hidden.toList())
    }

    fun reset(api: String) = save(api, emptyList(), emptySet())

    /** The rows to draw: hidden ones left out, the saved order first, new rows after it */
    fun <T> rowsFor(api: String, rows: List<Pair<String, T>>): List<Pair<String, T>> {
        val hide = hidden(api)
        val order = order(api)
        if (hide.isEmpty() && order.isEmpty()) return rows
        val rank = if (order.isEmpty()) emptyMap() else order.withIndex().associate { (i, n) -> n to i }
        return rows.filter { it.first !in hide }.sortedBy { (name, _) -> rank[name] ?: Int.MAX_VALUE }
    }

    // ------------------------------------------------------------------ rows of other sources on the same Home

    /** At most this many other sources, each with its first [MIX_ROWS] rows: Home stays quick */
    const val MIX_MAX = 3
    private const val MIX_ROWS = 3
    private const val MIX_KEY = "desktop_home_mix"
    internal const val MIX_TTL_MS = 10 * 60_000L

    private data class MixedKey(
        val current: String?,
        val sources: List<String>,
        val kidsVersion: Int,
        val profileIndex: Int,
    )

    private val mixedScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val mixedCache = java.util.concurrent.ConcurrentHashMap<MixedKey, Pair<Long, List<Pair<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList>>>>()
    private val mixedInFlight = java.util.concurrent.ConcurrentHashMap<MixedKey, kotlinx.coroutines.Deferred<List<Pair<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList>>>>()
    private val mixedCacheGen = java.util.concurrent.atomic.AtomicLong(0L)
    internal var nowMs: () -> Long = System::currentTimeMillis

    private fun mixedKey(current: String?, sources: List<String> = mixed()): MixedKey = MixedKey(
        current = current,
        sources = sources,
        kidsVersion = com.lagradost.desktop.core.Kids.version,
        profileIndex = runCatching { com.lagradost.cloudstream3.utils.DataStoreHelper.selectedKeyIndex }.getOrDefault(0),
    )

    /** The other sources whose first rows are shown under the rows of the Home source */
    fun mixed(): List<String> { version; return read(MIX_KEY) }
    fun setMixed(list: List<String>) {
        write(MIX_KEY, list.take(MIX_MAX))
        clearMixedCache()
    }

    /** Cached mixed rows for [current] if still within TTL, otherwise empty */
    fun cachedMixed(current: String?): List<Pair<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList>> {
        val sources = mixed()
        if (sources.isEmpty()) return emptyList()
        val key = mixedKey(current, sources)
        val entry = mixedCache[key] ?: return emptyList()
        if (nowMs() - entry.first < MIX_TTL_MS) return entry.second
        mixedCache.remove(key, entry)
        return emptyList()
    }

    /** Clears cached mixed rows and detaches any in-flight fetches so the next load fetches fresh rows */
    fun clearMixedCache() {
        mixedCacheGen.incrementAndGet()
        mixedCache.clear()
        mixedInFlight.clear()
    }

    /** Sweeps expired mixed-home rows and bounds retained entries across source/profile switches. */
    fun trimMixedCache(maxEntries: Int = 8) {
        val now = nowMs()
        mixedCache.entries.removeIf { now - it.value.first >= MIX_TTL_MS }
        val limit = maxEntries.coerceAtLeast(0)
        if (mixedCache.size > limit) {
            mixedCache.entries.sortedBy { it.value.first }.take(mixedCache.size - limit).forEach { mixedCache.remove(it.key, it.value) }
        }
    }

    /** The first rows of every mixed-in source but [current], named "Row · Source"; loaded after the source's own rows, slow ones are left out */
    suspend fun loadMixed(current: String?): List<Pair<String, com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList>> {
        val sources = mixed()
        if (sources.isEmpty()) return emptyList()
        val key = mixedKey(current, sources)
        mixedCache[key]?.let { entry ->
            if (nowMs() - entry.first < MIX_TTL_MS) return entry.second
            mixedCache.remove(key, entry)
        }
        val gen = mixedCacheGen.get()
        val deferred = mixedInFlight.computeIfAbsent(key) {
            mixedScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                val apis = sources.filter { it != current }.mapNotNull { com.lagradost.cloudstream3.APIHolder.getApiFromNameNull(it) }
                    .filter { it.hasMainPage && com.lagradost.desktop.core.Kids.allows(it) }
                if (apis.isEmpty()) return@async emptyList()
                val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
                val rows = kotlinx.coroutines.coroutineScope {
                    apis.map { api ->
                        async(kotlinx.coroutines.Dispatchers.IO) {
                            val repo = com.lagradost.cloudstream3.ui.APIRepository(api)
                            (0 until minOf(MIX_ROWS, api.mainPage.size)).map { i ->
                                async {
                                    val res = kotlinx.coroutines.withTimeoutOrNull(20_000L) { repo.getMainPage(1, i) }
                                    if (res == null) timedOut.set(true)
                                    (res as? com.lagradost.cloudstream3.mvvm.Resource.Success)?.value.orEmpty()
                                        .filterNotNull().flatMap { it.items }.filter { it.list.isNotEmpty() }
                                }
                            }.flatMap { it.await() }.map { list ->
                                val name = "${list.name} · ${api.name}"
                                name to com.lagradost.cloudstream3.ui.home.HomeViewModel.ExpandableHomepageList(com.lagradost.cloudstream3.HomePageList(name, list.list, list.isHorizontalImages), 1, false)
                            }
                        }
                    }.flatMap { it.await() }.distinctBy { it.first } // a source that answers every request with the same rows: one of each (a repeated row key crashes Home)
                }
                if (rows.isNotEmpty() && !timedOut.get() && mixedCacheGen.get() == gen) {
                    mixedCache[key] = nowMs() to rows
                    trimMixedCache()
                }
                rows
            }.also { d ->
                d.invokeOnCompletion { mixedInFlight.remove(key, d) }
            }
        }
        deferred.start()
        return deferred.await()
    }

    /** The "Customise Home" window: a switch and two arrows for every row of the page that is showing */
    fun showDialog(api: String, names: List<String>) {
        Overlays.show(
            Overlays.Dialog(title = "Customise Home", secondary = "Reset", close = "Done", width = 520.dp, onSecondary = { reset(api) }) {
                val c = Fluent.colors
                val saved = order(api)
                // the saved order first, then rows that were never placed
                val list = remember { mutableStateListOf<String>().also { it.addAll(names.sortedBy { n -> saved.indexOf(n).let { i -> if (i < 0) Int.MAX_VALUE else i } }) } }
                val off = remember { mutableStateListOf<String>().also { it.addAll(hidden(api)) } }
                fun commit() = save(api, list.toList(), off.toSet())
                Column(Modifier.fillMaxWidth()) {
                    FText("Choose which rows of $api appear on Home and in what order.", color = c.textSecondary, modifier = Modifier.padding(bottom = 10.dp))
                    Column(Modifier.fillMaxWidth().heightIn(max = 380.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        list.forEachIndexed { i, name ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                FText(name, Modifier.weight(1f), color = if (name in off) c.textTertiary else c.text, maxLines = 1)
                                IconButton(Icons.ChevronUp, { if (i > 0) { list.add(i - 1, list.removeAt(i)); commit() } }, tooltip = "Move up", kind = ButtonKind.Subtle, size = 30.dp)
                                IconButton(Icons.ChevronDown, { if (i < list.lastIndex) { list.add(i + 1, list.removeAt(i)); commit() } }, tooltip = "Move down", kind = ButtonKind.Subtle, size = 30.dp)
                                ToggleSwitch(name !in off, { on -> if (on) off.remove(name) else off.add(name); commit() })
                            }
                        }
                    }
                    // other sources whose first rows come under these (a few, so Home stays quick)
                    val others = remember {
                        runCatching { com.lagradost.desktop.DesktopBootstrap.activity.let { ctx -> with(com.lagradost.cloudstream3.utils.AppContextUtils) { ctx.filterProviderByPreferredMedia() } } }
                            .getOrDefault(emptyList()).map { it.name }.filter { it != api }.distinct()
                    }
                    if (others.isNotEmpty()) {
                        val mix = remember { mutableStateListOf<String>().also { it.addAll(mixed()) } }
                        FText("Also show rows from", color = c.text, modifier = Modifier.padding(top = 16.dp, bottom = 2.dp))
                        FText("The first rows of up to $MIX_MAX other sources, under the rows above.", color = c.textSecondary, style = Fluent.type.caption, modifier = Modifier.padding(bottom = 6.dp))
                        Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (name in others) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                FText(name, Modifier.weight(1f), color = if (name in mix) c.text else c.textTertiary, maxLines = 1)
                                ToggleSwitch(name in mix, { on ->
                                    if (on) { if (mix.size < MIX_MAX) mix.add(name) } else mix.remove(name)
                                    setMixed(mix.toList())
                                }, enabled = name in mix || mix.size < MIX_MAX)
                            }
                        }
                    }
                }
            },
        )
    }
}
