package com.lagradost.desktop.player

import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.ui.player.CSPlayerLoading
import com.lagradost.cloudstream3.ui.player.EmbeddedSubtitlesFetchedEvent
import com.lagradost.cloudstream3.ui.player.ErrorEvent
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.PlayerEvent
import com.lagradost.cloudstream3.ui.player.PlayerEventSource
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.PositionEvent
import com.lagradost.cloudstream3.ui.player.StatusEvent
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.SubtitleOrigin
import com.lagradost.cloudstream3.ui.player.VideoEndedEvent
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.ui.screens.player.PlayerSession
import com.sun.jna.Pointer
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.awt.EventQueue
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MpvPlayerEventGenerationTest {

    private var savedHeadless: Boolean = false
    private var savedActiveMpv: MpvPlayer? = null
    private var savedActiveSession: PlayerSession? = null

    @Before
    fun setUp() {
        savedHeadless = MpvPlayer.headless
        savedActiveMpv = MpvPlayer.active
        savedActiveSession = PlayerSession.active
        MpvPlayer.headless = true
    }

    @After
    fun tearDown() {
        MpvPlayer.headless = savedHeadless
        MpvPlayer.active = savedActiveMpv
        PlayerSession.active = savedActiveSession
    }

    /** Offline fake Mpv proxy that never loads libmpv and exits its event loop immediately on wakeup. */
    private fun fakeMpv(): Mpv {
        val nextHandle = AtomicLong(100L)
        val latches = ConcurrentHashMap<Long, CountDownLatch>()
        return Proxy.newProxyInstance(Mpv::class.java.classLoader, arrayOf(Mpv::class.java)) { _, method, args ->
            when (method.name) {
                "mpv_create" -> {
                    val peer = nextHandle.incrementAndGet()
                    latches[peer] = CountDownLatch(1)
                    Pointer(peer)
                }
                "mpv_wait_event" -> {
                    val ptr = args?.firstOrNull() as? Pointer
                    val peer = ptr?.let { Pointer.nativeValue(it) }
                    if (peer != null) {
                        latches[peer]?.await(200, TimeUnit.MILLISECONDS)
                    }
                    null
                }
                "mpv_wakeup", "mpv_terminate_destroy", "mpv_destroy" -> {
                    val ptr = args?.firstOrNull() as? Pointer
                    val peer = ptr?.let { Pointer.nativeValue(it) }
                    if (peer != null) {
                        latches[peer]?.countDown()
                    }
                    null
                }
                else -> when (method.returnType) {
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Boolean::class.javaPrimitiveType -> false
                    else -> null
                }
            }
        } as Mpv
    }

    private fun drainMainLooper() {
        // Two round-trips ensure any invokeLater scheduled while draining has also completed.
        EventQueue.invokeAndWait {}
        EventQueue.invokeAndWait {}
    }

    private fun ensureDesktopBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = File.createTempFile("mpv-gen-test", "").also {
                it.delete()
                it.mkdirs()
                it.deleteOnExit()
            }
            DesktopBootstrap.init(if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else dir)
        }
    }

    @Test
    fun queuedStaleEventsAndListenerCallbacksAreSuppressedAfterRelease() {
        val player = MpvPlayer { fakeMpv() }
        val receivedEvents = CopyOnWriteArrayList<PlayerEvent>()
        val listenerCalls = AtomicInteger(0)

        player.initCallbacks(eventHandler = { receivedEvents.add(it) })
        player.exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                listenerCalls.incrementAndGet()
            }
        })

        // Enqueue on the EDT so MessageQueue.processDueMessages() cannot drain before release() runs.
        EventQueue.invokeAndWait {
            player.postEvent(PositionEvent(PlayerEventSource.Player, 10_000L, 12_000L, 60_000L))
            player.postEvent(StatusEvent(CSPlayerLoading.IsPlaying, CSPlayerLoading.IsPlaying))
            player.notifyListeners { it.onPlaybackStateChanged(Player.STATE_READY) }
            player.release()
            // Calls posted after release() must also return early without enqueueing.
            player.postEvent(ErrorEvent(PlaybackException("stale error", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
            player.notifyListeners { it.onPlaybackStateChanged(Player.STATE_ENDED) }
        }

        drainMainLooper()

        assertTrue(receivedEvents.isEmpty(), "Zero stale PlayerEvents should reach eventHandler after release(), got: $receivedEvents")
        assertEquals(0, listenerCalls.get(), "Zero stale Player.Listener callbacks should fire after release()")
    }

    @Test
    fun inBatchStaleEventsAreSuppressedWhenReleaseRunsDuringFirstCallback() {
        val player = MpvPlayer { fakeMpv() }
        val receivedEvents = CopyOnWriteArrayList<PlayerEvent>()
        val listenerCalls = AtomicInteger(0)

        player.initCallbacks(eventHandler = { event ->
            receivedEvents.add(event)
            if (event is VideoEndedEvent) {
                // Simulates auto-advance calling release() while remaining events are already polled in due[].
                player.release()
            }
        })
        player.exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                listenerCalls.incrementAndGet()
            }
        })

        // Queue all messages on the EDT in one turn so a single MessageQueue.processDueMessages() call
        // polls [VideoEndedEvent, PositionEvent, ErrorEvent, notifyListeners] into its local `due` list.
        EventQueue.invokeAndWait {
            player.postEvent(VideoEndedEvent())
            player.postEvent(PositionEvent(PlayerEventSource.Player, 59_000L, 59_500L, 60_000L))
            player.postEvent(ErrorEvent(PlaybackException("late error", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
            player.notifyListeners { it.onIsPlayingChanged(true) }
        }

        drainMainLooper()

        assertEquals(1, receivedEvents.size, "Only the initial VideoEndedEvent should be delivered, got: $receivedEvents")
        assertTrue(receivedEvents[0] is VideoEndedEvent)
        assertEquals(0, listenerCalls.get(), "Remaining listener callbacks in the same due batch must be suppressed")
    }

    @Test
    fun releaseRemovesDelayedRunnablesFromMainHandler() {
        val player = MpvPlayer { fakeMpv() }
        val ensurePlaying = Runnable {}
        val checkNativeOutput = Runnable {}
        val liveStallCheck = Runnable {}
        val refreshTracks = Runnable {}

        player.mainHandler.postDelayed(ensurePlaying, 60_000L)
        player.mainHandler.postDelayed(checkNativeOutput, 60_000L)
        player.mainHandler.postDelayed(liveStallCheck, 60_000L)
        player.mainHandler.postDelayed(refreshTracks, 60_000L)

        assertTrue(player.mainHandler.hasCallbacks(ensurePlaying))
        assertTrue(player.mainHandler.hasCallbacks(checkNativeOutput))
        assertTrue(player.mainHandler.hasCallbacks(liveStallCheck))
        assertTrue(player.mainHandler.hasCallbacks(refreshTracks))

        player.release()

        assertFalse(player.mainHandler.hasCallbacks(ensurePlaying), "ensurePlaying delayed callback must be removed on release")
        assertFalse(player.mainHandler.hasCallbacks(checkNativeOutput), "checkNativeOutput delayed callback must be removed on release")
        assertFalse(player.mainHandler.hasCallbacks(liveStallCheck), "liveStallCheck delayed callback must be removed on release")
        assertFalse(player.mainHandler.hasCallbacks(refreshTracks), "refreshTracks delayed callback must be removed on release")
    }

    @Test
    fun reusedMpvPlayerResumesEventDeliveryOnNextLoadPlayer() {
        ensureDesktopBootstrapped()
        val player = MpvPlayer { fakeMpv() }
        val receivedEvents = CopyOnWriteArrayList<PlayerEvent>()
        val listenerStates = CopyOnWriteArrayList<Int>()
        val stalePosition = PositionEvent(PlayerEventSource.Player, 50_000L, 55_000L, 60_000L)
        val freshPosition = PositionEvent(PlayerEventSource.Player, 0L, 1_000L, 60_000L)

        player.initCallbacks(eventHandler = { event ->
            receivedEvents.add(event)
            if (event is VideoEndedEvent) {
                player.release()
                player.loadPlayer(
                    context = DesktopBootstrap.activity,
                    sameEpisode = false,
                    link = null,
                    data = null,
                    startPosition = 0L,
                    subtitles = emptySet(),
                    subtitle = null,
                    autoPlay = true,
                    preview = false,
                )
                player.postEvent(freshPosition)
                player.notifyListeners { it.onPlaybackStateChanged(Player.STATE_READY) }
            }
        })
        player.exoPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                listenerStates.add(playbackState)
            }
        })

        try {
            // Queue a batch where the first event releases AND immediately reinitializes via loadPlayer(),
            // proving that the generation token (not just isReleased) drops the stale trailing event
            // while allowing new-generation events through.
            EventQueue.invokeAndWait {
                player.postEvent(VideoEndedEvent())
                player.postEvent(stalePosition)
                player.notifyListeners { it.onPlaybackStateChanged(Player.STATE_ENDED) }
            }

            drainMainLooper()

            assertFalse(receivedEvents.contains(stalePosition), "Stale event from previous generation must not be delivered even after re-init")
            assertTrue(receivedEvents.contains(freshPosition), "Fresh event from new generation must be delivered after loadPlayer()")
            assertEquals(listOf(Player.STATE_READY), listenerStates, "Only new-generation listener callback should fire")
        } finally {
            player.release()
            drainMainLooper()
        }
    }

    @Test
    fun playerSessionReleaseForReloadResetsProgressAndGuardsIdleOnEvent() {
        ensureDesktopBootstrapped()
        val failureRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        EventQueue.invokeAndWait {
            val vm = PlayerGeneratorViewModel()
            val sync = SyncViewModel()
            val generator = ExtractorLinkGenerator(emptyList(), emptyList())
            val session = PlayerSession(
                vm = vm,
                generator = generator,
                index = 0,
                sync = sync,
                exit = {},
            )
            try {
                var flushed = false
                session.playerActive = true
                session.progressLastPosition = 42_000L
                session.pendingProgress = { flushed = true }

                session.releaseForReload()

                assertTrue(flushed, "releaseForReload() should flush pending progress of the outgoing episode")
                assertEquals(-1L, session.progressLastPosition, "progressLastPosition must reset to -1L")
                assertNull(session.pendingProgress, "pendingProgress must reset to null")
                assertFalse(session.playerActive, "playerActive must be false after releaseForReload()")
                assertNotNull(session.loadingText, "loadingText must remain visible while loading the next episode")

                // Dispatch stale playback events directly while playerActive is false.
                session.onEvent(StatusEvent(CSPlayerLoading.IsPlaying, CSPlayerLoading.IsPlaying))
                session.onEvent(PositionEvent(PlayerEventSource.Player, 42_000L, 45_000L, 60_000L))
                session.onEvent(ErrorEvent(PlaybackException("stale episode error", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)))
                session.onEvent(
                    EmbeddedSubtitlesFetchedEvent(
                        listOf(SubtitleData("Stale Sub", "stale", "1", SubtitleOrigin.EMBEDDED_IN_VIDEO, "text/vtt", emptyMap(), "en"))
                    )
                )
                session.onEvent(VideoEndedEvent())

                assertFalse(session.picture, "Stale StatusEvent must not set picture=true while idle")
                assertNotNull(session.loadingText, "Stale StatusEvent must not dismiss loading screen while idle")
                assertNull(session.failure, "Stale ErrorEvent must not set failure while idle")
                assertEquals(0L, session.positionMs, "Stale PositionEvent must not overwrite positionMs while idle")
                assertEquals(-1L, session.progressLastPosition, "Stale PositionEvent must not update progressLastPosition while idle")
                assertNull(session.pendingProgress, "Stale PositionEvent must not queue pendingProgress while idle")
            } catch (t: Throwable) {
                failureRef.set(t)
            } finally {
                session.release()
            }
        }
        drainMainLooper()
        failureRef.get()?.let { throw it }
    }
}
