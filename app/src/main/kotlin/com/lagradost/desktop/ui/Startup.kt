package com.lagradost.desktop.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.theme.LocalSharedInfiniteTransition
import com.lagradost.desktop.ui.fluent.FText
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentMotion
import com.lagradost.desktop.ui.fluent.LocalUiMotionPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's one loading screen. The native splash (only the logo, see src/main/splash) shows while Java starts; the window then
 * opens with the same logo. Reveal Home when it has usable content, even if other extensions are still loading.
 * The normal plugin signals and [MAX_MS] bound the wait when Home has no early result.
 */
object Startup {
    /** The app is on screen (dialogs that wait for the start, such as the profile picker, come after this) */
    val revealed = CompletableDeferred<Unit>()
    internal val homeReady = CompletableDeferred<Unit>()

    /** What the start is waiting for, shown under the line */
    var stage by mutableStateOf("")

    const val MAX_MS = 3_000L

    /** Bounded splash grace window so Home reveals immediately with skeleton + live extension loading indicator instead of a long blank splash */
    const val REVEAL_MAX_MS = 500L
    const val REVEAL_ONLINE_WAIT_MS = 350L

    internal val warmingFlow = MutableStateFlow(false)

    /** The main pages are being prepared off screen under the loader (see ScreenWarmup in AppShell): the loader may stay this much longer for it */
    var warming: Boolean
        get() = warmingFlow.value
        set(value) {
            warmingFlow.value = value
        }
    const val WARM_MS = 3_000L

    /** The extension update (a background job that can take a minute) is waited for this long, no longer */
    const val ONLINE_WAIT_MS = 1_200L
    const val LOGO_DP = 88

    /** Bounded timeout fallback for post-reveal chores in headless or setup-wizard sessions */
    const val POST_REVEAL_TIMEOUT_MS = 15_000L

    /** Suspends until [revealed] completes, or returns after [timeoutMs] so headless/setup sessions still run post-launch chores. */
    suspend fun awaitRevealed(timeoutMs: Long = POST_REVEAL_TIMEOUT_MS, signal: Deferred<Unit> = revealed) {
        withTimeoutOrNull(timeoutMs) { signal.await() }
    }
}

private fun homeSettled(): Boolean = runCatching {
    val vm = com.lagradost.desktop.core.AppVms.get<com.lagradost.cloudstream3.ui.home.HomeViewModel>()
    val api = vm.apiName.value
    // no extension chosen for Home: nothing to wait for
    if (api.isNullOrBlank() || api == com.lagradost.cloudstream3.ui.APIRepository.noneApi.name) return@runCatching true
    val page = vm.page.value
    page is com.lagradost.cloudstream3.mvvm.Resource.Success || page is com.lagradost.cloudstream3.mvvm.Resource.Failure
}.getOrDefault(true)

/**
 * Reactively waits for startup readiness signals (local plugins, online plugins, optional screen warmup)
 * without fixed sleep floors or polling loops, while preserving [maxMs], [warmMs], and [onlineWaitMs]
 * as upper safety caps and short-circuiting immediately if the setup wizard route becomes active.
 */
internal suspend fun awaitStartupReadiness(
    isSafeMode: Boolean,
    isSetupNow: () -> Boolean,
    setupFlow: Flow<Boolean>,
    localPluginsReady: Deferred<Unit>,
    onlinePluginsReady: Deferred<Unit>,
    warmingFlow: MutableStateFlow<Boolean>,
    engineReady: Deferred<Unit> = CompletableDeferred(Unit),
    homeReady: Deferred<Unit>? = null,
    maxMs: Long = Startup.MAX_MS,
    warmMs: Long = Startup.WARM_MS,
    onlineWaitMs: Long = Startup.ONLINE_WAIT_MS,
    clockMs: () -> Long = System::currentTimeMillis,
    onStage: (String) -> Unit = {},
) {
    if (!engineReady.isCompleted) {
        onStage("Starting")
        engineReady.await()
    }
    if (isSetupNow()) return
    // A warm start has nothing to observe. Avoid an extra dispatch and setup-flow
    // subscription on the window thread when all required signals have arrived.
    val pluginsReady = isSafeMode || homeReady?.isCompleted == true ||
        (localPluginsReady.isCompleted && onlinePluginsReady.isCompleted)
    if (pluginsReady && !warmingFlow.value) return
    val started = clockMs()
    fun remaining(capMs: Long): Long = (capMs - (clockMs() - started)).coerceAtLeast(0L)

    suspend fun waitForPlugin(signal: Deferred<Unit>, waitMs: Long) {
        withTimeoutOrNull(waitMs) {
            kotlinx.coroutines.selects.select<Unit> {
                signal.onAwait { }
                if (homeReady != null) homeReady.onAwait { }
            }
        }
    }

    coroutineScope {
        val readiness = launch {
            if (!isSafeMode && homeReady?.isCompleted != true && !localPluginsReady.isCompleted) {
                val waitMs = remaining(maxMs)
                if (waitMs > 0L) {
                    onStage("Loading extensions")
                    waitForPlugin(localPluginsReady, waitMs)
                }
            }
            if (!isSafeMode && homeReady?.isCompleted != true && !onlinePluginsReady.isCompleted) {
                val waitMs = minOf(remaining(onlineWaitMs), remaining(maxMs))
                if (waitMs > 0L) {
                    onStage("Updating extensions")
                    waitForPlugin(onlinePluginsReady, waitMs)
                }
            }
            if (warmingFlow.value) {
                val waitMs = remaining(maxMs + warmMs)
                if (waitMs > 0L) {
                    onStage("Getting ready")
                    withTimeoutOrNull(waitMs) { warmingFlow.first { !it } }
                }
            }
        }
        val setupWatcher = launch {
            setupFlow.first { it }
            readiness.cancel()
        }
        readiness.join()
        setupWatcher.cancel()
    }
}

@Composable
fun StartupReveal(content: @Composable () -> Unit) {
    // The app is the same composition under the loader and after it. Called from two places as it was, everything was thrown away and built a second
    // time the moment the loader had gone (every page, at every start), and a video opened during the loader (a link or a file the app was started
    // with) was torn down in the middle: its controls window stayed, and after Back the window was empty for good.
    val latest by androidx.compose.runtime.rememberUpdatedState(content)
    val app = remember { androidx.compose.runtime.movableContentOf { latest() } }
    if (Startup.revealed.isCompleted) {
        app()
        return
    }
    val c = Fluent.colors
    val logo = remember {
        com.lagradost.desktop.platform.AppIcon.logoBitmap()?.let {
            BitmapPainter(it, filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
        }
    }
    val leave = remember { Animatable(0f) } // 0 -> 1: the loader fades away, the app settles in
    var gone by remember { mutableStateOf(false) }
    var showLine by remember { mutableStateOf(false) }
    // the line and the stage text fade in (they popped in at once)
    val lineAlpha by androidx.compose.animation.core.animateFloatAsState(if (showLine) 1f else 0f, tween(240, easing = LinearEasing))
    var frames by remember { mutableStateOf(0) }
    // the loader's own pauses (a frozen line is what a slow start looks like): logged when the app is revealed
    val pauses = remember { StringBuilder() }
    var pauseCount by remember { mutableStateOf(0) }
    // the app is mounted only once engineReady completes, and drawn under the (opaque) loader once settled
    var engineSettled by remember { mutableStateOf(com.lagradost.desktop.DesktopBootstrap.engineReady.isCompleted) }
    var drawApp by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val first = withFrameNanos { it }
        var previous = first
        var lastPause = first
        while (!gone) {
            val now = withFrameNanos { it }
            frames++
            val gapMs = (now - previous) / 1_000_000
            if (gapMs > 50) {
                lastPause = now
                pauseCount++
                if (pauses.length < 400) pauses.append((now - first) / 1_000_000).append(':').append(gapMs).append("ms(").append(Startup.stage.ifEmpty { "-" }.take(9)).append(if (showLine) ",line" else "").append(if (leave.value > 0f) ",fade" else if (drawApp) ",draw" else "").append(") ")
            }
            // The moving line only when the start is slow (1.2 s) and the window has been calm for a moment: the first ~0.8 s after the window opens are its own first draws
            // and the app being built under the loader (pauses of 0.1-0.5 s, measured), and a line that freezes there is what looks like a hang.
            // Until then the logo stands alone, as in the native splash before it; a quick start never shows the line.
            if (!showLine && now - first >= 1_200_000_000L && now - lastPause >= 300_000_000L) showLine = true
            previous = now
        }
    }
    LaunchedEffect(Unit) {
        val started = System.currentTimeMillis()
        if (!engineSettled) {
            Startup.stage = "Starting"
            com.lagradost.desktop.DesktopBootstrap.engineReady.await()
            engineSettled = true
        }
        val pm = com.lagradost.cloudstream3.plugins.PluginManager
        awaitStartupReadiness(
            isSafeMode = pm.isSafeMode(),
            isSetupNow = { com.lagradost.desktop.core.Navigator.current.route is com.lagradost.desktop.core.Route.Setup },
            setupFlow = snapshotFlow { com.lagradost.desktop.core.Navigator.current.route is com.lagradost.desktop.core.Route.Setup },
            localPluginsReady = pm.localPluginsReady,
            onlinePluginsReady = pm.onlinePluginsReady,
            warmingFlow = Startup.warmingFlow,
            homeReady = Startup.homeReady,
            engineReady = com.lagradost.desktop.DesktopBootstrap.engineReady,
            maxMs = Startup.REVEAL_MAX_MS,
            onlineWaitMs = Startup.REVEAL_ONLINE_WAIT_MS,
            onStage = { stage ->
                if (stage != Startup.stage) {
                    android.util.Log.i("Startup", "waiting for: $stage (${System.currentTimeMillis() - started} ms)")
                    Startup.stage = stage
                }
            },
        )
        android.util.Log.i("Startup", "settled after ${System.currentTimeMillis() - started} ms (local=${pm.loadedLocalPlugins} online=${pm.loadedOnlinePlugins} home=${homeSettled()})")
        Startup.stage = ""
        // The app's first draw happens under the still loader, not in the fade. Confirm the draw via
        // Compose's frame clock instead of fixed sleeps; low-end PC mode skips jank-settling waits.
        drawApp = true
        val drawStart = withFrameNanos { it }
        var prevDraw = withFrameNanos { it }
        if (!com.lagradost.desktop.ui.fluent.Appearance.light) {
            val drawGapMs = (prevDraw - drawStart) / 1_000_000L
            if (drawGapMs > 50L) {
                val calmCapNanos = 500_000_000L
                while (prevDraw - drawStart < calmCapNanos) {
                    val next = withFrameNanos { it }
                    val gapMs = (next - prevDraw) / 1_000_000L
                    prevDraw = next
                    if (gapMs <= 50L) break
                }
            }
        }
        leave.animateTo(1f, tween(FluentMotion.ms(180).coerceAtLeast(1), easing = FluentMotion.standard))
        gone = true
        android.util.Log.i("Startup", "loader: $frames frames, $pauseCount pauses over 50 ms: $pauses")
        com.lagradost.desktop.platform.StartupProfile.mark("Startup.revealed")
        Startup.revealed.complete(Unit)
    }
    Box(Modifier.fillMaxSize()) {
        // The app is not drawn while the loader is up (only from the moment the start has settled, under the opaque loader, for its first draw); when the reveal begins it is drawn as it is (no alpha, no scale: a whole-window layer that
        // fades in and grows a little was two off-screen passes per frame and soft text, which a weak graphics chip showed as stutter and flicker)
        // and the loader, a plain colour with the logo, fades away over it
        if (engineSettled) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (drawApp || leave.value > 0f) 1f else 0f }) { app() }
        }
        if (!gone) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { alpha = 1f - leave.value; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }.background(c.bg),
                contentAlignment = Alignment.Center,
            ) {
                val accent = c.accent
                val track = c.text.copy(alpha = 0.10f)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // the logo sits exactly where the native splash showed it
                    if (logo != null) Image(logo, "CloudStream", Modifier.size(Startup.LOGO_DP.dp))
                    Box(Modifier.height(28.dp))
                    // one slim indeterminate line
                    StartupProgressLine(
                        showLine = showLine,
                        lineAlpha = lineAlpha,
                        track = track,
                        accent = accent,
                    )
                    Box(Modifier.height(12.dp))
                    FText(Startup.stage, style = Fluent.type.caption, color = c.textTertiary, maxLines = 1, modifier = Modifier.graphicsLayer { alpha = lineAlpha })
                }
            }
        }
    }
}

@Composable
internal fun StartupProgressLine(
    showLine: Boolean,
    lineAlpha: Float,
    track: Color,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val policy = LocalUiMotionPolicy.current
    val animate = showLine && lineAlpha > 0f && policy.continuousAnimationsActive
    val phaseState = if (animate) {
        LocalSharedInfiniteTransition.current.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart),
            label = "StartupProgressLine",
        )
    } else {
        androidx.compose.runtime.rememberUpdatedState(0.5f)
    }
    Box(
        modifier
            .width(132.dp)
            .height(3.dp)
            .graphicsLayer { alpha = lineAlpha }
            .drawBehind {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(track, cornerRadius = r)
                val w = size.width * 0.32f
                val x = if (animate) {
                    (size.width + w) * FluentMotion.standard.transform(phaseState.value) - w
                } else {
                    (size.width - w) * 0.5f
                }
                val left = x.coerceAtLeast(0f)
                val right = (x + w).coerceAtMost(size.width)
                if (right > left) drawRoundRect(accent, Offset(left, 0f), Size(right - left, size.height), r)
            },
    )
}
