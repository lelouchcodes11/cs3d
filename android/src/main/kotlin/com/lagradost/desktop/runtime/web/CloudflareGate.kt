package com.lagradost.desktop.runtime.web

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.preference.PreferenceManager
import com.lagradost.desktop.runtime.AndroidRuntime

/**
 * Settings > General > Cloudflare solvers. Off: no page is opened to pass a Cloudflare check. The extension's request just fails, as it
 * would on a site that cannot be passed, and nothing flashes up on the screen. Read on every use (a switch in Settings applies at once).
 */
object CloudflareGate {
    private const val TAG = "CloudflareGate"
    const val KEY = "cloudflare_solvers_key"

    /** desktop: the host can suppress interactive checks while allowing hidden checks. */
    @Volatile var windowsAllowed: () -> Boolean = { true }

    @Volatile internal var solversOnOverrideForTest: Boolean? = null

    val solversOn: Boolean
        get() {
            solversOnOverrideForTest?.let { return it }
            val context = AndroidRuntime.applicationContext ?: return true
            return runCatching { PreferenceManager.getDefaultSharedPreferences(context).getBoolean(KEY, true) }.getOrDefault(true)
        }

    fun hasWebView(v: View?): Boolean {
        if (v is WebView) return true
        if (v is ViewGroup) for (i in 0 until v.getChildCount()) if (hasWebView(v.getChildAt(i))) return true
        return false
    }

    fun findCancel(v: View?): View? {
        if (v is TextView && v.getText().toString().trim().equals("cancel", ignoreCase = true)) return v
        if (v is ViewGroup) for (i in 0 until v.getChildCount()) findCancel(v.getChildAt(i))?.let { return it }
        return null
    }

    /** Monotonic counter incremented on every [clearRetryCooldowns] call so stale solves from earlier epochs cannot write failure cooldowns. */
    private val clearEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    /** A solve in progress that the user can stop: a hidden browser loading a page to get the clearance cookie of [host] */
    class Solve(val host: String, internal val cancel: () -> Unit, val epoch: Long = clearEpoch.get()) {
        val startedAt = System.currentTimeMillis()
        @Volatile var cancelled: Boolean = false
            internal set
    }

    /** Unified verification handoff phase tracked per host across native and sandboxed flows. */
    enum class Phase {
        HIDDEN_SOLVING,
        WINDOW_OPEN,
        COMPLETING,
        BLOCKED,
        FAILED,
    }

    /** Structured reason for a user-facing Cloudflare/browser recovery notice. */
    enum class NoticeReason {
        SOLVERS_DISABLED,
        CANCELLED_COOLDOWN,
        FAILED_COOLDOWN,
        WEBVIEW2_MISSING,
        WEBVIEW2_INIT_FAILED,
        JCEF_INIT_FAILED,
    }

    /** Returns the backend-appropriate initialization failure notice reason. */
    fun browserInitFailureReason(usesWebView2: Boolean = WebRuntime.usesWebView2): NoticeReason =
        if (usesWebView2) NoticeReason.WEBVIEW2_INIT_FAILED else NoticeReason.JCEF_INIT_FAILED

    /** Active actionable notice rendered in the bottom-right status chip. */
    data class HandoffNotice(
        val host: String,
        val reason: NoticeReason,
        val detail: String? = null,
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val handoffLock = Any()
    private val seenNotices = java.util.concurrent.ConcurrentHashMap<Pair<String, NoticeReason>, Long>()

    /** Observable verification phase per normalized host. */
    var hostPhases: Map<String, Phase> by mutableStateOf(emptyMap())
        private set

    /** Observable active recovery notice (null when dismissed or none active). */
    var activeNotice: HandoffNotice? by mutableStateOf(null)
        private set

    /** True while any host has an open check window or is finishing its post-pass handoff. */
    val suppressesProgressChip: Boolean
        get() = hostPhases.values.any { it == Phase.WINDOW_OPEN || it == Phase.COMPLETING }

    private fun normalizeHost(host: String): String = host.trim().lowercase()

    fun phaseOf(host: String): Phase? = hostPhases[normalizeHost(host)]

    fun setPhase(host: String, phase: Phase) {
        val key = normalizeHost(host)
        if (key.isEmpty()) return
        synchronized(handoffLock) {
            if (hostPhases[key] != phase) {
                hostPhases = hostPhases + (key to phase)
            }
        }
    }

    fun markWindowOpen(host: String) = setPhase(host, Phase.WINDOW_OPEN)

    fun markCompleting(host: String) = setPhase(host, Phase.COMPLETING)

    fun clearPhase(host: String) {
        val key = normalizeHost(host)
        if (key.isEmpty()) return
        synchronized(handoffLock) {
            if (key in hostPhases) {
                hostPhases = hostPhases - key
            }
        }
    }

    /**
     * Publishes a deduplicated user-facing notice for [host] and [reason] and records the corresponding
     * [Phase.BLOCKED] or [Phase.FAILED] phase. Repeated requests for the same host and reason are ignored
     * until cooldowns/notices are cleared.
     */
    fun publishNotice(host: String, reason: NoticeReason, detail: String? = null): Boolean {
        val key = normalizeHost(host)
        if (key.isEmpty()) return false
        val now = System.currentTimeMillis()
        val phase = when (reason) {
            NoticeReason.WEBVIEW2_MISSING, NoticeReason.WEBVIEW2_INIT_FAILED, NoticeReason.JCEF_INIT_FAILED -> Phase.FAILED
            NoticeReason.SOLVERS_DISABLED, NoticeReason.CANCELLED_COOLDOWN, NoticeReason.FAILED_COOLDOWN -> Phase.BLOCKED
        }
        synchronized(handoffLock) {
            if (hostPhases[key] != phase) {
                hostPhases = hostPhases + (key to phase)
            }
            val dedupKey = key to reason
            if (seenNotices.putIfAbsent(dedupKey, now) != null) return false
            activeNotice = HandoffNotice(key, reason, detail, now)
            return true
        }
    }

    /** Dismisses the currently displayed recovery chip while keeping deduplication for the same host/reason. */
    fun dismissNotice() {
        synchronized(handoffLock) {
            activeNotice = null
        }
    }

    /** Clears all handoff phases and notices (used by tests for clean isolation). */
    internal fun resetHandoffForTest() {
        synchronized(handoffLock) {
            hostPhases = emptyMap()
            activeNotice = null
            seenNotices.clear()
        }
    }

    /** The solves in progress (the bar with the Cancel button follows this list) */
    val solves = androidx.compose.runtime.mutableStateListOf<Solve>()
    private val cancelledHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val CANCELLED_MS = 2 * 60_000L

    /** A check that was tried and did not end in a clearance (a page that needs a click, a site that blocks this PC): not tried again for a while, so the next title is not held up by it again */
    private val failedHosts = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val FAILED_MS = 10 * 60_000L

    /** How long a check that nobody sees may take: a clearance that comes by itself comes in a few seconds; a page that waits for a click is not waited for (the extension goes on without that site) */
    const val UNATTENDED_MS = 25_000L

    fun markFailed(host: String) {
        failedHosts[normalizeHost(host)] = System.currentTimeMillis()
        Log.i(TAG, "no clearance came for $host: it is left alone for ${FAILED_MS / 60_000} minutes")
        if (inUseHost(host)) publishNotice(host, NoticeReason.FAILED_COOLDOWN)
    }

    /** Records a 10-minute failure cooldown for [solve]'s host unless the solve was user-cancelled or superseded by [clearRetryCooldowns]. */
    fun markFailed(solve: Solve) {
        val shouldMark = synchronized(this) {
            val currentEpoch = clearEpoch.get()
            if (solve.cancelled || solve.epoch < currentEpoch) {
                Log.i(TAG, "ignoring stale failure for ${solve.host} (cancelled=${solve.cancelled}, epoch=${solve.epoch}, clearEpoch=$currentEpoch)")
                false
            } else {
                failedHosts[normalizeHost(solve.host)] = System.currentTimeMillis()
                true
            }
        }
        if (shouldMark) {
            Log.i(TAG, "no clearance came for ${solve.host}: it is left alone for ${FAILED_MS / 60_000} minutes")
            if (inUseHost(solve.host)) publishNotice(solve.host, NoticeReason.FAILED_COOLDOWN)
        }
    }

    internal fun recentlyFailed(host: String): Boolean = failedHosts[normalizeHost(host)]?.let { System.currentTimeMillis() - it < FAILED_MS } == true

    private fun recentlyCancelled(host: String): Boolean = cancelledHosts[normalizeHost(host)]?.let { System.currentTimeMillis() - it <= CANCELLED_MS } == true

    fun beginSolve(host: String, cancel: () -> Unit): Solve = Solve(host, cancel).also {
        solves.add(it)
        val key = normalizeHost(host)
        synchronized(handoffLock) {
            val current = hostPhases[key]
            if (current != Phase.WINDOW_OPEN && current != Phase.COMPLETING) {
                hostPhases = hostPhases + (key to Phase.HIDDEN_SOLVING)
            }
        }
    }

    fun endSolve(solve: Solve) {
        solves.remove(solve)
        val key = normalizeHost(solve.host)
        synchronized(handoffLock) {
            if (hostPhases[key] == Phase.HIDDEN_SOLVING && solves.none { normalizeHost(it.host) == key }) {
                hostPhases = hostPhases - key
            }
        }
    }

    /** Optional host-side hook invoked when [clearRetryCooldowns] is called (e.g., to propagate to the sandbox worker). */
    @Volatile var onClearRetryCooldowns: (() -> Unit)? = null

    /** Clears temporary per-host failure/cancel cooldowns and repeated-dialog pauses (e.g. when the user clicks Reload). */
    fun clearRetryCooldowns() {
        synchronized(this) {
            clearEpoch.incrementAndGet()
            failedHosts.clear()
            cancelledHosts.clear()
            shown.clear()
            pausedUntil = 0L
        }
        synchronized(handoffLock) {
            seenNotices.clear()
            activeNotice = null
            val remaining = hostPhases.filterValues { it != Phase.BLOCKED && it != Phase.FAILED }
            if (remaining.size != hostPhases.size) hostPhases = remaining
        }
        runCatching { CaptchaQuiet.clearAll() }
        runCatching { onClearRetryCooldowns?.invoke() }
    }

    /** The user pressed Cancel: every solve in progress is stopped, and those sites are left alone for two minutes (their next request is not held up again) */
    fun cancelSolves() {
        val now = System.currentTimeMillis()
        for (s in solves.toList()) {
            s.cancelled = true
            cancelledHosts[normalizeHost(s.host)] = now
            Log.i(TAG, "the solve for ${s.host} was cancelled by the user")
            runCatching { s.cancel() }
        }
    }

    // ---- only the extension in use: a plugin that checks its site while it loads (AnimePahe does, at every start of the app) must not put a
    // Cloudflare window on the screen of someone who is on another extension. The app tells which extensions are in use and which plugin / site belongs to whom.

    /** Set by the app: the names of the extensions the user is working with now (the one on Home, the title pages that are open); null: all of them (a search in all extensions) */
    @Volatile var activeApis: () -> Set<String>? = { null }

    /** Set by the app: the same as [activeApis] for a window, as a set (a search in all extensions lists every extension) */
    @Volatile var activeApisForWindows: () -> Set<String> = { emptySet() }

    /** Set by the app: the names of the extensions of the plugin whose classes [loader] loaded */
    @Volatile var apisOfLoader: (ClassLoader?) -> Set<String> = { emptySet() }

    /** Set by the app: the names of the extensions whose site is [host] */
    @Volatile var apisOfHost: (String) -> Set<String> = { emptySet() }

    /** Set by the app: true while the user is on the Extensions or Settings page (a plugin's own settings window is wanted there) */
    @Volatile var managingExtensions: () -> Boolean = { false }

    /** The first class of a plugin on the call stack: who asked for a window (null: the app itself did) */
    fun callingPluginClass(): Class<*>? = runCatching {
        StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { s ->
            s.map { it.declaringClass }.filter { runCatching { apisOfLoader(it.classLoader).isNotEmpty() }.getOrDefault(false) }.findFirst().orElse(null)
        }
    }.getOrNull()

    /**
     * An extension's own window that nobody asked for (a donation or news popup it opens when it loads, or when it is first used): shown only when that
     * extension is the one in use, or when the user is on the Extensions or Settings page. True when the window must not be shown.
     */
    fun refuseIdlePopup(owner: Class<*>?): Boolean {
        if (owner == null) return false
        val apis = runCatching { apisOfLoader(owner.classLoader) }.getOrDefault(emptySet())
        Log.d(TAG, "a window of ${owner.name} (loader ${owner.classLoader?.javaClass?.simpleName}) belongs to ${apis.joinToString()}")
        if (apis.isEmpty()) return false
        if (inUse(apis, owner.name)) return false
        if (runCatching { managingExtensions() }.getOrDefault(false)) return false
        Log.i(TAG, "a window of ${owner.name} is not shown: ${apis.joinToString()} is not the extension in use")
        return true
    }

    private var lastNotInUseLog = 0L
    private var lastNoOwnerLog = 0L

    private fun inUse(apis: Set<String>, what: String, window: Boolean = false): Boolean {
        // not an extension's own request (a video host, an extractor, a class of the app): nothing to judge it by
        if (apis.isEmpty()) {
            val now = System.currentTimeMillis()
            if (now - lastNoOwnerLog > 30_000) { lastNoOwnerLog = now; Log.i(TAG, "the Cloudflare check of $what belongs to no extension: shown") }
            return true
        }
        // null = every extension (a search in all of them). A failed lookup (the app is still starting) is "none": a window nobody asked for is worse than a failed request
        val active = try { if (window) activeApisForWindows() else activeApis() } catch (e: Throwable) { Log.w(TAG, "which extensions are in use is not known yet: $e"); emptySet() } ?: return true
        if (apis.any { it in active }) return true
        val now = System.currentTimeMillis()
        if (now - lastNotInUseLog > 10_000) { lastNotInUseLog = now; Log.i(TAG, "the Cloudflare check of $what is not shown: ${apis.joinToString()} is not the extension in use (${active.joinToString()})") }
        return false
    }

    /** [inUse] without a log line: for polling */
    private fun inUseQuiet(owner: Class<*>): Boolean {
        val apis = runCatching { apisOfLoader(owner.classLoader) }.getOrDefault(emptySet())
        if (apis.isEmpty()) return true
        // a window: see activeApisForWindows
        val active = runCatching { activeApisForWindows() }.getOrDefault(emptySet())
        return apis.any { it in active }
    }

    private val held = java.util.concurrent.ConcurrentHashMap.newKeySet<Class<*>>()

    /**
     * A Cloudflare window that an extension asked for before the user was using it (AnimePahe checks its site as it loads, with another extension on Home) is not
     * dropped: dropping it told the extension "dismissed", and the extension then refused to ask again for a while, so the window never opened when the user did
     * switch to that extension. It is held until the extension is in use ([then] gets true, on the main thread) or [maxMs] have passed ([then] gets false).
     * False when a window of that extension is already held (the caller refuses this one as before).
     */
    fun holdUntilInUse(owner: Class<*>, maxMs: Long, then: (Boolean) -> Unit): Boolean {
        if (!held.add(owner)) return false
        val started = System.currentTimeMillis()
        Thread({
            var ok = false
            while (System.currentTimeMillis() - started < maxMs) {
                if (inUseQuiet(owner)) { ok = true; break }
                try { Thread.sleep(400) } catch (_: InterruptedException) { break }
            }
            held.remove(owner)
            android.os.Handler(android.os.Looper.getMainLooper()).post { then(ok) }
        }, "cloudflare-hold").apply { isDaemon = true; start() }
        return true
    }

    /** Whether the extension that owns [host] is one the user is using */
    fun inUseHost(host: String): Boolean = inUse(runCatching { apisOfHost(host) }.getOrDefault(emptySet()), host)

    /** Whether the extension that owns the plugin class [owner] is one the user is using */
    fun inUseOwner(owner: Class<*>?): Boolean = inUse(runCatching { apisOfLoader(owner?.classLoader) }.getOrDefault(emptySet()), owner?.name ?: "a dialog", window = true)

    /** Returns the policy/cooldown block reason for [host], or null if solving is allowed by policy. */
    internal fun blockReasonFor(host: String): NoticeReason? {
        if (!solversOn) return NoticeReason.SOLVERS_DISABLED
        if (recentlyCancelled(host)) return NoticeReason.CANCELLED_COOLDOWN
        if (recentlyFailed(host)) return NoticeReason.FAILED_COOLDOWN
        return null
    }

    /** Whether policy and cooldowns allow solving for [host] (independent of whether its extension is currently active in [inUseHost]). */
    fun allowsSolvingPolicy(host: String): Boolean = blockReasonFor(host) == null

    /** Whether a page may be opened to pass the check of [host]: the solvers are on, the extension is in use and the user did not just cancel that site's */
    fun allowsSolving(host: String): Boolean {
        val reason = blockReasonFor(host)
        if (reason != null) {
            // Stay silent for background inactive extensions; only notify for extensions the user is actively using.
            if (inUseHost(host)) publishNotice(host, reason)
            return false
        }
        return inUseHost(host)
    }

    /**
     * Whether a hidden check of [host] that did not pass by itself may be shown to the user in a window (to tick the box): [allowsSolving], and for a site of an
     * extension, that extension is one on screen (also each one during a search in all extensions). A site of no extension (a video host while sources load) may.
     */
    fun allowsWindowFor(host: String): Boolean = windowsAllowed() && allowsSolving(host) && inUse(runCatching { apisOfHost(host) }.getOrDefault(emptySet()), host, window = true)

    /** The user closed the check window of [host]: that site is left alone for two minutes, like a Cancel of the bar */
    fun cancelledByUser(host: String) {
        cancelledHosts[normalizeHost(host)] = System.currentTimeMillis()
        Log.i(TAG, "the check window of $host was closed by the user")
    }

    /**
     * A page of an extension in the sandbox that asks to be shown in a window (its challenge dialog): the same rules as for one that runs in the app. The solvers are on,
     * one of [apis] (the extension's sources) is in use. (That such windows are not coming over and over is checked when the window is shown, see [refuseBrowserDialog].)
     */
    fun allowsDialogFor(apis: Set<String>, what: String): Boolean = windowsAllowed() && solversOn && inUse(apis, what, window = true)

    /** The Cancel of a page dialog: its own Cancel button is pressed (the extension is told), or the dialog is cancelled */
    fun cancelBrowserDialog(content: View?, cancel: () -> Unit) {
        val button = findCancel(content)
        if (button != null) runCatching { button.performClick() }.onFailure { cancel() } else cancel()
    }

    private val shown = ArrayDeque<Long>()
    private var pausedUntil = 0L
    private const val WINDOW_MS = 120_000L
    private const val MAX_IN_WINDOW = 2
    private const val PAUSE_MS = 20 * 60_000L

    /** Another page in a dialog while a few were just shown and closed (a check that never ends in a cookie): paused for a while, not shown again and again */
    internal fun keepsOpening(): Boolean = synchronized(this) {
        val now = System.currentTimeMillis()
        if (now < pausedUntil) return true
        shown.addLast(now)
        while (shown.isNotEmpty() && now - shown.first() > WINDOW_MS) shown.removeFirst()
        if (shown.size > MAX_IN_WINDOW) {
            pausedUntil = now + PAUSE_MS
            shown.clear()
            Log.w(TAG, "pages in dialogs were asked for ${MAX_IN_WINDOW + 1} times within ${WINDOW_MS / 1000} s: none is shown for the next ${PAUSE_MS / 60_000} minutes (Settings > Advanced > Network and security > Pass Cloudflare checks turns them off for good)")
            runCatching { AndroidRuntime.host.showToast("A site's Cloudflare check keeps coming back, so no more check windows for ${PAUSE_MS / 60_000} minutes. Settings > Advanced > Network and security > Pass Cloudflare checks turns them off.", true) }
            true
        } else false
    }

    /**
     * An extension's own challenge dialog (a page in a dialog with a Cancel button, like Nepu's) that must not be shown: the Cancel button is pressed
     * for the user, so the extension gets its "not solved" answer at once instead of waiting two minutes behind a window nobody sees. That is when
     * the solvers are off, and when such dialogs keep coming (a check that cannot be passed opens, closes and opens again on every request).
     * True when the dialog was refused (it must not be shown).
     */
    fun refuseBrowserDialog(content: View?, owner: Class<*>? = null, cancel: () -> Unit): Boolean {
        if (!hasWebView(content)) return false
        if (windowsAllowed() && solversOn && inUseOwner(owner) && !keepsOpening()) return false
        Log.i(TAG, "a page in a dialog was asked for and is not shown")
        cancelBrowserDialog(content, cancel)
        return true
    }
}
