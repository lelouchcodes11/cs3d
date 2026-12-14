package com.lagradost.desktop.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ProduceStateScope
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.CreationExtras
import com.lagradost.cloudstream3.SearchResponse
import java.awt.EventQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

// ---------------------------------------------------------------------------------------------
// LiveData -> Compose
// ---------------------------------------------------------------------------------------------

/** The engine's LiveData as Compose state (null until the first value) */
@Composable
fun <T> LiveData<T>.observeAsState(): State<T?> {
    val live = this
    val state = remember(live) { mutableStateOf(live.value) }
    DisposableEffect(live) {
        val observer = Observer<T> { state.value = it }
        live.observeForever(observer)
        onDispose { live.removeObserver(observer) }
    }
    return state
}

// ---------------------------------------------------------------------------------------------
// ViewModels
// ---------------------------------------------------------------------------------------------

/** A set of upstream ViewModels with one lifetime (the app, or one page) */
class VmScope {
    val store = ViewModelStore()

    inline fun <reified T : ViewModel> get(): T =
        ViewModelProvider.create(store, ViewModelProvider.NewInstanceFactory.instance, CreationExtras.Empty)[T::class]

    fun clear() = store.clear()
}

/** ViewModels that live as long as the app (home, search, library, downloads, plugins) */
object AppVms {
    val scope = VmScope()
    inline fun <reified T : ViewModel> get(): T = scope.get<T>()
}

@Composable
inline fun <reified T : ViewModel> appVm(): T = remember { AppVms.get<T>() }

// ---------------------------------------------------------------------------------------------
// Navigation
// ---------------------------------------------------------------------------------------------

sealed interface Route {
    data object Home : Route
    /** [only]: search in this extension only (Home page search); null searches all extensions */
    data class Search(val query: String? = null, val nonce: Long = System.nanoTime(), val only: String? = null) : Route
    data object Library : Route

    /** New episodes of followed titles and what airs this week */
    data object Schedule : Route

    /** Watch time, genres, studios and the rest of what was watched */
    data object Stats : Route

    /** What was started and not finished: the full list behind Continue watching */
    data object History : Route

    /** A person from TMDB: photo, biography and the films and series they are in */
    data class Person(val id: Int, val name: String, val image: String?) : Route

    /** The whole cast and crew of a title (TMDB id), with its seasons for the season picker */
    data class FullCast(val title: String, val tmdbId: Int, val isMovie: Boolean, val seasons: List<Int> = emptyList(), val initialSeason: Int? = null) : Route
    data object Downloads : Route
    data object Extensions : Route
    data class Settings(val page: String? = null) : Route

    /** Title page of a movie, series, anime, ... */
    data class Details(
        val url: String,
        val apiName: String,
        val name: String,
        val poster: String? = null,
        val startAction: Int = 0,
        val startValue: Int? = null,
    ) : Route

    /**
     * A full list ("See all"). [more] asks the extension for the next page when it has one: it answers the whole list so far and whether another
     * page can follow (a catalog of 20 titles is the first page of hundreds)
     */
    data class Section(
        val title: String,
        val items: List<SearchResponse>,
        val more: (suspend () -> Pair<List<SearchResponse>, Boolean>)? = null,
    ) : Route

    /** First run wizard */
    data object Setup : Route

    /** Dev only: glyph chart */
    data class Icons(val start: String) : Route

    /** The video player; the generator is the engine object that loads links and episodes */
    data class Player(
        val generator: com.lagradost.cloudstream3.ui.player.VideoGenerator<*>,
        val index: Int,
        val syncData: HashMap<String, String>? = null,
    ) : Route
}

enum class Tab(val route: Route) {
    Home(Route.Home), Search(Route.Search()), Library(Route.Library), Schedule(Route.Schedule), Downloads(Route.Downloads),
    Extensions(Route.Extensions), Settings(Route.Settings())
}

private fun Route.tab(): Tab? = when (this) {
    Route.Home -> Tab.Home
    is Route.Search -> Tab.Search
    Route.Library -> Tab.Library
    Route.Schedule -> Tab.Schedule
    Route.Stats -> Tab.Library
    Route.Downloads -> Tab.Downloads
    // Extensions live inside Settings now: the Settings item of the navigation stays lit on that page
    Route.Extensions -> Tab.Settings
    is Route.Settings -> Tab.Settings
    else -> null
}

/** Typed in-memory UI state scoped to a single navigation [Entry] lifetime */
class EntryStateStore {
    private val values = HashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getOrPut(key: String, defaultValue: () -> T): T {
        val existing = values[key]
        if (existing != null) return existing as T
        return defaultValue().also { values[key] = it }
    }

    operator fun contains(key: String): Boolean = key in values

    val size: Int get() = values.size

    fun clear() = values.clear()
}

/** One page in the back stack, with the ViewModels and UI state that only live while it is in the stack */
class Entry(val route: Route) {
    val id = nextId++
    val vms = VmScope()
    val uiState = EntryStateStore()

    /** A page opened with "play / resume" starts the player once; coming back to it (Back from the player) must not start it again */
    var autoStartDone = false

    /** Releases ViewModels and per-entry UI state when this entry leaves the back stack */
    fun clear() {
        vms.clear()
        uiState.clear()
    }

    private companion object {
        var nextId = 0L
    }
}

/** The active navigation [Entry] provided by `PageHost` (null outside `PageHost` or during off-screen warmup) */
val LocalNavEntry = staticCompositionLocalOf<Entry?> { null }

/**
 * Remembers UI state scoped to the active navigation [Entry] so Back navigation restores it without serialization.
 * Falls back to plain [remember] during off-screen warmup (`LocalWarmup.current`) or when no [LocalNavEntry] is present.
 */
@Composable
fun <T : Any> rememberEntryState(key: String, init: () -> T): T {
    val warming = com.lagradost.desktop.ui.shell.LocalWarmup.current
    val entry = if (warming) null else LocalNavEntry.current
    return remember(entry?.id, key, warming) {
        entry?.uiState?.getOrPut(key, init) ?: init()
    }
}

private class EntryProducedState<T>(initialValue: T) {
    val state: MutableState<T> = mutableStateOf(initialValue)
    var loaded: Boolean = false
    var loadedKeys: List<Any?> = emptyList()
}

private class EntryProduceStateScope<T>(
    state: MutableState<T>,
    override val coroutineContext: CoroutineContext,
) : ProduceStateScope<T>, MutableState<T> by state {
    override suspend fun awaitDispose(onDispose: () -> Unit): Nothing {
        try {
            suspendCancellableCoroutine<Nothing> {}
        } finally {
            onDispose()
        }
    }
}

/**
 * Like [androidx.compose.runtime.produceState], but retains the resolved value and last completed input keys in [Entry.uiState].
 * On Back navigation, restores the retained value on frame 1 and skips re-running [producer] when [keys] match the completed load.
 * Re-runs [producer] when [keys] change or if a prior load did not finish. Bypasses [Entry.uiState] during off-screen warmup.
 */
@Composable
fun <T> produceEntryState(
    key: String,
    initialValue: T,
    vararg keys: Any?,
    producer: suspend ProduceStateScope<T>.() -> Unit,
): State<T> {
    val holder = rememberEntryState(key) { EntryProducedState(initialValue) }
    val keyList = keys.toList()
    LaunchedEffect(holder, keyList) {
        if (holder.loaded && holder.loadedKeys == keyList) return@LaunchedEffect
        holder.loaded = false
        EntryProduceStateScope(holder.state, coroutineContext).producer()
        coroutineContext.ensureActive()
        holder.loadedKeys = keyList
        holder.loaded = true
    }
    return holder.state
}

/** Set by an open native video page: starts its orderly exit and runs the given step when the core is gone; false when it has nothing to wait for */
object PlayerExit {
    @Volatile
    var hook: ((() -> Unit) -> Boolean)? = null
}

object Navigator {
    class BackInterceptor(val enabled: () -> Boolean, val onBack: () -> Boolean)
    class RetryHandler(val route: Route, val onRetry: () -> Unit)

    val stack = mutableStateListOf(Entry(Route.Home))
    private val backInterceptors = mutableStateListOf<BackInterceptor>()
    private val retryHandlers = mutableStateListOf<RetryHandler>()
    val current: Entry get() = stack.last()
    // the first-run set-up sits on top of Home but is not a page to go back from: its own "Skip setup" is the way out (the Back buttons stay dim)
    private val canGoBackState = androidx.compose.runtime.derivedStateOf {
        stack.lastOrNull()?.route !is Route.Setup &&
            (stack.size > 1 || backInterceptors.any { it.enabled() })
    }
    val canGoBack: Boolean get() = canGoBackState.value

    fun registerBackInterceptor(enabled: () -> Boolean = { true }, onBack: () -> Boolean): () -> Unit {
        val interceptor = BackInterceptor(enabled, onBack)
        backInterceptors.add(interceptor)
        return { backInterceptors.remove(interceptor) }
    }

    internal fun clearBackInterceptors() {
        backInterceptors.clear()
    }

    fun registerRetryHandler(route: Route, onRetry: () -> Unit): () -> Unit {
        val handler = RetryHandler(route, onRetry)
        retryHandlers.add(handler)
        return { retryHandlers.remove(handler) }
    }

    fun retryCurrent(): Boolean {
        val activeRoute = stack.lastOrNull()?.route ?: return false
        val handler = retryHandlers.asReversed().firstOrNull { it.route == activeRoute } ?: return false
        handler.onRetry()
        return true
    }

    internal fun clearRetryHandlers() {
        retryHandlers.clear()
    }

    /** The nav pane item that stays selected: the last top level page in the stack */
    private val selectedTabState = androidx.compose.runtime.derivedStateOf {
        stack.asReversed().firstNotNullOfOrNull { it.route.tab() } ?: Tab.Home
    }
    val selectedTab: Tab get() = selectedTabState.value

    /** Bumped on every navigation, for transitions that need direction */
    var lastWasBack by mutableStateOf(false)

    /** True for the moment before a video page opens: the shell dims the page that is being left (see [go]) */
    var enteringPlayer by mutableStateOf(false)
        private set
    const val ENTER_PLAYER_MS = 150
    private var pendingEnter: (() -> Unit)? = null
    private var playerOpenedAt = 0L

    /** The video page that waits for the dim opens now (the dim is over, or something else was asked for in the meantime: that comes after it, in order) */
    private fun flushEntering() {
        val push = pendingEnter ?: return
        pendingEnter = null
        push()
        enteringPlayer = false
    }

    fun go(route: Route) {
        // a kids profile opens Settings and Extensions only with a grown-up's PIN
        if (Kids.needsGuard(route) && Kids.active) return Kids.guard { goNow(route) }
        goNow(route)
    }

    private fun goNow(route: Route) {
        EventQueue.invokeLater {
            flushEntering()
            val top = stack.last().route
            if (top == route && route !is Route.Search) return@invokeLater
            // a search page is reused: the new query replaces the old one
            if (route is Route.Search && top is Route.Search) {
                val old = stack.removeAt(stack.lastIndex)
                old.clear()
            }
            // Into a video: the page first dims to the player's dark page, then the video page (which has a window of its own that no fade reaches)
            // takes over. It was a hard cut from a bright page to black.
            val dimMs = if (route is Route.Player && top !is Route.Player) com.lagradost.desktop.ui.fluent.FluentMotion.ms(ENTER_PLAYER_MS) else 0
            // a double click on Play (or on an episode) opened the video twice, one page on the other, and Back had to be pressed twice
            if (route is Route.Player && top is Route.Player && System.currentTimeMillis() - playerOpenedAt < 700) return@invokeLater
            // Linux and macOS play with the system's libmpv: without it the video page could not even be built (the window broke and stayed dark)
            if (route is Route.Player && !com.lagradost.desktop.DesktopPlatform.isWindows && com.lagradost.desktop.player.Mpv.unavailableReason != null) {
                com.lagradost.desktop.ui.Toasts.show("Videos need libmpv, which is not installed. Install it (Debian/Ubuntu: sudo apt install libmpv2, Fedora: mpv-libs, Arch: mpv) and start the app again.", true)
                return@invokeLater
            }
            val push = {
                if (route is Route.Player) playerOpenedAt = System.currentTimeMillis()
                lastWasBack = false
                stack.add(Entry(route))
                // the oldest page above the first one goes: Back still ends on Home after a long chain of titles
                while (stack.size > 40) stack.removeAt(1).clear()
            }
            if (dimMs <= 0) push() else {
                enteringPlayer = true
                pendingEnter = push
                javax.swing.Timer(dimMs) { flushEntering() }.apply { isRepeats = false; start() }
            }
        }
    }

    /**
     * Selecting a nav pane item. The item of the section you are in takes you back to its first page, as a tab bar does (Home > title page,
     * Home again: back on Home, not a second Home on top with the title page behind it, which Back then opened again); the pages left are let go.
     */
    fun goTab(tab: Tab) {
        EventQueue.invokeLater {
            flushEntering()
            // by the kind of page, not equality: a search page carries its query and a nonce, so Search > title > Search never found the search
            // page and put a second, empty one on top of the title (the same for a Settings page opened on a section)
            val root = stack.indexOfLast { it.route::class == tab.route::class }
            val inside = root >= 0 && root < stack.lastIndex && stack.last().route !is Route.Player &&
                stack.subList(root + 1, stack.size).none { val t = it.route.tab(); t != null && t != tab }
            if (inside) {
                lastWasBack = true
                while (stack.size > root + 1) stack.removeAt(stack.lastIndex).clear()
            } else go(tab.route)
        }
    }

    /** Drops the whole history and shows [route] */
    fun reset(route: Route) {
        EventQueue.invokeLater {
            flushEntering()
            stack.forEach { it.clear() }
            stack.clear()
            lastWasBack = false
            stack.add(Entry(route))
        }
    }

    fun back(): Boolean {
        if (com.lagradost.desktop.ui.shell.PinLock.covered) return false
        if (com.lagradost.desktop.ui.fluent.Overlays.dialogs.isNotEmpty()) return false
        // an Android dialog of an extension (its settings, a prompt) has the Back key first, as on Android
        if (com.lagradost.desktop.ui.DesktopUiHost.closeTopAndroidDialog()) return true
        // Back in the moment a video page is about to open: it does not open
        if (pendingEnter != null) {
            pendingEnter = null
            enteringPlayer = false
            return true
        }
        if (stack.lastOrNull()?.route is Route.Setup) return false
        // LIFO local Back interceptors (e.g. nested Settings sub-pages or open Downloads folders) run before popping the route stack
        for (interceptor in backInterceptors.asReversed().toList()) {
            if (interceptor.enabled() && interceptor.onBack()) return true
        }
        if (stack.size <= 1) return false
        val pop = {
            EventQueue.invokeLater {
                flushEntering()
                if (stack.size > 1 && stack.last().route !is Route.Setup) {
                    lastWasBack = true
                    stack.removeAt(stack.lastIndex).clear()
                }
            }
        }
        // a native video page lets its video core go before it is taken apart (see PlayerSession.closeThen)
        if (stack.last().route is Route.Player && PlayerExit.hook?.invoke(pop) == true) return true
        pop()
        return true
    }

    fun openDetails(card: SearchResponse, startAction: Int = 0, startValue: Int? = null) =
        go(Route.Details(card.url, card.apiName, card.name, card.posterUrl, startAction, startValue))

    fun search(query: String?, only: String? = null) {
        // a link pasted into a search box plays (a video link, a magnet) or opens (a CloudStream link) instead of being searched for as words
        if (query != null && com.lagradost.desktop.ui.DropOpen.isLink(query) && com.lagradost.desktop.ui.DropOpen.openText(query)) return
        if (query != null) com.lagradost.desktop.ui.shell.ShellState.searchText = query
        go(Route.Search(query, only = only))
    }
}

/**
 * Entry points the engine's code calls where the Android app navigated with its NavController
 * (opening a result, deep links). Active when the native UI runs.
 */
object NativeUi {
    @Volatile
    var active = false

    fun loadResult(url: String, apiName: String, name: String, startAction: Int, startValue: Int?): Boolean {
        if (!active) return false
        val target = Route.Details(url, apiName, name, null, startAction, startValue)
        if (Navigator.stack.lastOrNull()?.route is Route.Player) {
            EventQueue.invokeLater {
                if (Navigator.stack.lastOrNull()?.route is Route.Player) {
                    val popAndGo = {
                        EventQueue.invokeLater {
                            if (Navigator.stack.lastOrNull()?.route is Route.Player && Navigator.stack.size > 1) {
                                Navigator.stack.removeAt(Navigator.stack.lastIndex).clear()
                            }
                            Navigator.go(target)
                        }
                    }
                    if (PlayerExit.hook?.invoke(popAndGo) == true) return@invokeLater
                    popAndGo()
                } else {
                    Navigator.go(target)
                }
            }
            return true
        }
        Navigator.go(target)
        return true
    }

    fun openPlayer(generator: com.lagradost.cloudstream3.ui.player.VideoGenerator<*>, index: Int, syncData: HashMap<String, String>?): Boolean {
        if (!active) return false
        Navigator.go(Route.Player(generator, index, syncData))
        return true
    }

    fun loadSearchResult(card: SearchResponse, startAction: Int, startValue: Int?): Boolean {
        if (!active) return false
        Navigator.openDetails(card, startAction, startValue)
        return true
    }
}

private val sharedIoTaskScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

/** Background work for UI actions: runs on the IO dispatcher, failures are logged instead of crashing */
fun ioTask(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): kotlinx.coroutines.Job =
    sharedIoTaskScope.launch {
        try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            com.lagradost.cloudstream3.mvvm.logError(t)
        }
    }

/** Engine navigation by Android destination id, mapped to native pages */
fun nativeNavigate(id: Int, args: android.os.Bundle?): Boolean {
    if (!NativeUi.active) return false
    return when (id) {
        com.lagradost.cloudstream3.R.id.global_to_navigation_player -> {
            val uuid = args?.getString("uuid") ?: return true
            val generator = com.lagradost.cloudstream3.ui.player.GeneratorPlayer.generators[uuid] ?: return true
            @Suppress("UNCHECKED_CAST", "DEPRECATION")
            val sync = args.getSerializable("syncData") as? HashMap<String, String>
            Navigator.go(Route.Player(generator, args.getInt("index"), sync))
            true
        }
        com.lagradost.cloudstream3.R.id.navigation_home -> { Navigator.goTab(Tab.Home); true }
        com.lagradost.cloudstream3.R.id.navigation_search -> { Navigator.goTab(Tab.Search); true }
        com.lagradost.cloudstream3.R.id.navigation_library -> { Navigator.goTab(Tab.Library); true }
        com.lagradost.cloudstream3.R.id.navigation_downloads -> { Navigator.goTab(Tab.Downloads); true }
        com.lagradost.cloudstream3.R.id.navigation_settings -> { Navigator.goTab(Tab.Settings); true }
        else -> false
    }
}

fun nativeBack(): Boolean {
    if (!NativeUi.active) return false
    Navigator.back()
    return true
}
