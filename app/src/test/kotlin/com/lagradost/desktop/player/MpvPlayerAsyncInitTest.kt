package com.lagradost.desktop.player

import android.content.ContextWrapper
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.ui.fluent.Appearance
import com.lagradost.desktop.ui.fluent.Upscaler
import com.lagradost.desktop.ui.screens.player.NativeVideo
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import java.awt.EventQueue
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MpvPlayerAsyncInitTest {

    private class AsyncFakeMpv : Mpv {
        private val nextHandle = AtomicInteger(0)
        private val nextRenderCtx = AtomicInteger(20_000)

        val createdHandles = Collections.synchronizedList(mutableListOf<Pointer>())
        val destroyedHandles = Collections.synchronizedSet(mutableSetOf<Pointer>())
        val destroyCounts = ConcurrentHashMap<Pointer, AtomicInteger>()
        val useAfterFreeErrors = Collections.synchronizedList(mutableListOf<String>())
        val optionSetCalls = Collections.synchronizedList(mutableListOf<Triple<Pointer, String, String>>())
        val propertySetCalls = Collections.synchronizedList(mutableListOf<Triple<Pointer, String, String>>())
        val propertySetThreads = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
        val commandAsyncCalls = Collections.synchronizedList(mutableListOf<Pair<Pointer, List<String?>>>())
        val createOnEdt = Collections.synchronizedList(mutableListOf<Boolean>())
        val initOnEdt = Collections.synchronizedList(mutableListOf<Boolean>())

        @Volatile var onInitialize: ((Pointer) -> Int)? = null
        @Volatile var onCommandAsync: ((Pointer, List<String?>) -> Unit)? = null
        @Volatile var onSetPropertyString: ((Pointer, String, String) -> Int)? = null
        @Volatile var onTerminateDestroy: ((Pointer) -> Unit)? = null

        private fun checkAlive(ctx: Pointer, op: String) {
            if (ctx in destroyedHandles) {
                useAfterFreeErrors.add("$op called on destroyed handle $ctx")
            }
        }

        fun destroyCount(ctx: Pointer): Int = destroyCounts[ctx]?.get() ?: 0

        override fun mpv_create(): Pointer {
            createOnEdt.add(EventQueue.isDispatchThread())
            val ptr = Pointer.createConstant(nextHandle.incrementAndGet().toLong())
            createdHandles.add(ptr)
            return ptr
        }

        override fun mpv_initialize(ctx: Pointer): Int {
            checkAlive(ctx, "mpv_initialize")
            initOnEdt.add(EventQueue.isDispatchThread())
            return onInitialize?.invoke(ctx) ?: 0
        }

        override fun mpv_destroy(ctx: Pointer) {
            mpv_terminate_destroy(ctx)
        }

        override fun mpv_terminate_destroy(ctx: Pointer) {
            destroyCounts.computeIfAbsent(ctx) { AtomicInteger(0) }.incrementAndGet()
            destroyedHandles.add(ctx)
            onTerminateDestroy?.invoke(ctx)
        }

        override fun mpv_wakeup(ctx: Pointer) {
            checkAlive(ctx, "mpv_wakeup")
        }

        override fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int {
            checkAlive(ctx, "mpv_set_option_string($name)")
            optionSetCalls.add(Triple(ctx, name, data))
            return 0
        }

        override fun mpv_command(ctx: Pointer, args: Array<String?>): Int {
            checkAlive(ctx, "mpv_command(${args.firstOrNull()})")
            return 0
        }

        override fun mpv_command_async(ctx: Pointer, reply_userdata: Long, args: Array<String?>): Int {
            checkAlive(ctx, "mpv_command_async(${args.firstOrNull()})")
            val list = args.toList()
            commandAsyncCalls.add(ctx to list)
            onCommandAsync?.invoke(ctx, list)
            return 0
        }

        override fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
            checkAlive(ctx, "mpv_set_property($name)")
            return 0
        }

        override fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int {
            checkAlive(ctx, "mpv_set_property_string($name=$data)")
            propertySetCalls.add(Triple(ctx, name, data))
            propertySetThreads.add(name to EventQueue.isDispatchThread())
            return onSetPropertyString?.invoke(ctx, name, data) ?: 0
        }

        override fun mpv_get_property_string(ctx: Pointer, name: String): Pointer? {
            checkAlive(ctx, "mpv_get_property_string($name)")
            return null
        }

        override fun mpv_get_property_osd_string(ctx: Pointer, name: String): Pointer? {
            checkAlive(ctx, "mpv_get_property_osd_string($name)")
            return null
        }

        override fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
            checkAlive(ctx, "mpv_get_property($name)")
            return 0
        }

        override fun mpv_observe_property(mpv: Pointer, reply_userdata: Long, name: String, format: Int): Int {
            checkAlive(mpv, "mpv_observe_property($name)")
            return 0
        }

        override fun mpv_unobserve_property(mpv: Pointer, registered_reply_userdata: Long): Int {
            checkAlive(mpv, "mpv_unobserve_property")
            return 0
        }

        override fun mpv_wait_event(ctx: Pointer, timeout: Double): Pointer? {
            checkAlive(ctx, "mpv_wait_event")
            Thread.sleep(5)
            return null
        }

        override fun mpv_request_log_messages(ctx: Pointer, min_level: String): Int {
            checkAlive(ctx, "mpv_request_log_messages")
            return 0
        }

        override fun mpv_free(data: Pointer?) {}

        override fun mpv_error_string(error: Int): String = "err:$error"

        override fun mpv_event_name(event: Int): String = "event:$event"

        override fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: Pointer): Int {
            checkAlive(mpv, "mpv_render_context_create")
            res.value = Pointer.createConstant(nextRenderCtx.incrementAndGet().toLong())
            return 0
        }

        override fun mpv_render_context_set_update_callback(ctx: Pointer, callback: Mpv.RenderUpdateCallback?, callbackCtx: Pointer?) {}

        override fun mpv_render_context_update(ctx: Pointer): Long = 0L

        override fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int = 0

        override fun mpv_render_context_free(ctx: Pointer) {}

        override fun mpv_render_context_get_info(ctx: Pointer, param: Mpv.RenderParam): Int = 0

        override fun mpv_get_time_us(ctx: Pointer): Long {
            checkAlive(ctx, "mpv_get_time_us")
            return 0L
        }
    }

    private fun ensureRuntimeBootstrapped() {
        if (!com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("mpv-player-async-init-test").toFile().apply { deleteOnExit() }
            com.lagradost.desktop.DesktopBootstrap.init(dir)
        }
    }

    private fun testLink(url: String = "https://example.com/video.mp4"): ExtractorLink = ExtractorLink(
        source = "Test",
        name = "Test 1080p",
        url = url,
        referer = "",
        quality = 1080,
        type = ExtractorLinkType.VIDEO,
    )

    private fun withAsyncGlobals(
        nativeWindow: (() -> Long)? = null,
        upscaler: Upscaler = Upscaler.Off,
        block: () -> Unit,
    ) {
        ensureRuntimeBootstrapped()
        val prevHeadless = MpvPlayer.headless
        val prevNativeWindow = MpvPlayer.nativeWindow
        val prevActive = MpvPlayer.active
        val prevBroken = NativeVideo.broken
        val prevUpscaler = Appearance.upscaler
        val prevNoProxy = System.getProperty("cloudstream.noproxy")
        try {
            System.setProperty("cloudstream.noproxy", "true")
            MpvPlayer.headless = false
            MpvPlayer.nativeWindow = nativeWindow
            NativeVideo.broken = false
            Appearance.upscaler = upscaler
            block()
        } finally {
            if (prevNoProxy == null) System.clearProperty("cloudstream.noproxy")
            else System.setProperty("cloudstream.noproxy", prevNoProxy)
            MpvPlayer.headless = prevHeadless
            MpvPlayer.nativeWindow = prevNativeWindow
            MpvPlayer.active = prevActive
            NativeVideo.broken = prevBroken
            Appearance.upscaler = prevUpscaler
        }
    }

    @Test
    fun loadPlayerFromEdtReturnsImmediatelyAndRunsInitOffEdt() {
        val nativeWindowOnEdt = AtomicBoolean(true)
        val initEntered = CountDownLatch(1)
        val allowInitFinish = CountDownLatch(1)
        val loadfileSent = CountDownLatch(1)

        withAsyncGlobals(
            nativeWindow = {
                nativeWindowOnEdt.set(EventQueue.isDispatchThread())
                0xCAFEBABEL
            },
            upscaler = Upscaler.Fsr,
        ) {
            val fake = AsyncFakeMpv()
            fake.onInitialize = {
                initEntered.countDown()
                assertTrue(allowInitFinish.await(10, TimeUnit.SECONDS))
                0
            }
            fake.onCommandAsync = { _, args ->
                if (args.firstOrNull() == "loadfile") loadfileSent.countDown()
            }

            val player = MpvPlayer(fake)
            val ctx = ContextWrapper(null)
            var edtDurationMs = -1L
            EventQueue.invokeAndWait {
                val start = System.nanoTime()
                player.loadPlayer(ctx, false, testLink(), null, null, emptySet(), null, true, false)
                edtDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            }

            assertTrue(edtDurationMs < 500L, "loadPlayer on EDT must return immediately without waiting for mpv_initialize (took ${edtDurationMs}ms)")
            assertTrue(initEntered.await(5, TimeUnit.SECONDS), "mpv_initialize should run on background worker")
            assertFalse(nativeWindowOnEdt.get(), "nativeWindow() must run off the AWT EDT")
            assertEquals(listOf(false), fake.createOnEdt, "mpv_create must not run on EDT")
            assertEquals(listOf(false), fake.initOnEdt, "mpv_initialize must not run on EDT")
            assertTrue(player.isInitializing, "player should report isInitializing while init is in flight")

            allowInitFinish.countDown()
            assertTrue(loadfileSent.await(5, TimeUnit.SECONDS), "loadfile should execute after async init finishes")
            assertTrue(player.native, "native flag should be true when nativeWindow returned non-zero")
            assertFalse(player.softwareFallback, "softwareFallback should be false on native init")
            assertFalse(NativeVideo.broken, "NativeVideo.broken must remain false")

            val glslOption = fake.optionSetCalls.firstOrNull { it.second == "glsl-shaders" }?.third
            assertTrue(!glslOption.isNullOrBlank(), "Upscaler.Fsr should configure glsl-shaders off EDT")

            player.release()
            player.destroyed.get(5, TimeUnit.SECONDS)
            assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
        }
    }

    @Test
    fun transientZeroNativeWindowFallsBackToSoftwareWithoutSettingBroken() {
        val handleValue = AtomicReference<Long>(0L)
        withAsyncGlobals(nativeWindow = { handleValue.get() }) {
            val fake1 = AsyncFakeMpv()
            val load1Done = CountDownLatch(1)
            fake1.onCommandAsync = { _, args -> if (args.firstOrNull() == "loadfile") load1Done.countDown() }

            val player1 = MpvPlayer(fake1)
            val ctx = ContextWrapper(null)
            EventQueue.invokeAndWait {
                player1.loadPlayer(ctx, false, testLink("https://example.com/first.mp4"), null, null, emptySet(), null, true, false)
            }

            assertTrue(load1Done.await(5, TimeUnit.SECONDS), "first load should complete with software fallback")
            assertFalse(player1.native, "player should fall back to software core when nativeWindow returns 0L")
            assertTrue(player1.softwareFallback, "softwareFallback should be true for this core")
            assertFalse(NativeVideo.broken, "transient canvas timeout must NOT set NativeVideo.broken = true")
            assertTrue(
                fake1.optionSetCalls.any { it.second == "vo" && it.third == "libmpv" },
                "software fallback must set vo=libmpv",
            )
            player1.release()
            player1.destroyed.get(5, TimeUnit.SECONDS)

            // Subsequent video in the same session still gets GPU rendering when canvas attaches normally.
            handleValue.set(0x4321L)
            val fake2 = AsyncFakeMpv()
            val load2Done = CountDownLatch(1)
            fake2.onCommandAsync = { _, args -> if (args.firstOrNull() == "loadfile") load2Done.countDown() }

            val player2 = MpvPlayer(fake2)
            EventQueue.invokeAndWait {
                player2.loadPlayer(ctx, false, testLink("https://example.com/second.mp4"), null, null, emptySet(), null, true, false)
            }

            assertTrue(load2Done.await(5, TimeUnit.SECONDS), "second load should complete with GPU rendering")
            assertTrue(player2.native, "second load should acquire native GPU core")
            assertFalse(player2.softwareFallback, "softwareFallback should be false on native core")
            assertFalse(NativeVideo.broken, "NativeVideo.broken must stay false")
            assertTrue(
                fake2.optionSetCalls.any { it.second == "wid" && it.third == 0x4321L.toString() },
                "second load should bind wid",
            )

            player2.release()
            player2.destroyed.get(5, TimeUnit.SECONDS)
            assertTrue(fake1.useAfterFreeErrors.isEmpty())
            assertTrue(fake2.useAfterFreeErrors.isEmpty())
        }
    }

    @Test
    fun startupPropertiesQueuedDuringPendingInitApplyToNewCore() {
        val initEntered = CountDownLatch(1)
        val allowInitFinish = CountDownLatch(1)
        val loadfileSent = CountDownLatch(1)

        withAsyncGlobals(nativeWindow = { 0x1111L }) {
            val fake = AsyncFakeMpv()
            fake.onInitialize = {
                initEntered.countDown()
                assertTrue(allowInitFinish.await(10, TimeUnit.SECONDS))
                0
            }
            fake.onCommandAsync = { _, args ->
                if (args.firstOrNull() == "loadfile") loadfileSent.countDown()
            }

            val player = MpvPlayer(fake)
            val ctx = ContextWrapper(null)
            val customStyle = com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getCurrentSavedStyle().copy(
                foregroundColor = 0xFFFFFF00.toInt(),
                backgroundColor = 0x80000000.toInt(),
                windowColor = 0,
                edgeType = 1,
                edgeColor = 0xFF000000.toInt(),
                font = null,
                elevation = 12,
                fixedTextSize = 30f,
            )

            EventQueue.invokeAndWait {
                player.loadPlayer(ctx, false, testLink(), null, null, emptySet(), null, true, false)
                player.setSubtitleOffset(500L)
                player.setMpvPropertyAsync("audio-delay", "0.250")
                player.setMpvPropertyAsync("volume", "85")
                player.setMpvPropertyAsync("mute", "yes")
                player.setMpvPropertyAsync("keepaspect", "no")
                player.setMpvPropertyAsync("panscan", "1.0")
                player.setPlaybackSpeed(1.5f)
                player.updateSubtitleStyle(customStyle)
            }

            assertTrue(initEntered.await(5, TimeUnit.SECONDS), "init worker should be blocked in mpv_initialize")
            allowInitFinish.countDown()
            assertTrue(loadfileSent.await(5, TimeUnit.SECONDS), "loadfile should run once init completes")

            val setCommands = fake.commandAsyncCalls
                .map { it.second }
                .filter { it.firstOrNull() == "set" && it.size >= 3 }
                .associate { it[1]!! to it[2]!! }

            assertEquals("0.5", setCommands["sub-delay"], "sub-delay should be flushed to new core")
            assertEquals("0.250", setCommands["audio-delay"], "audio-delay should be flushed to new core")
            assertEquals("85", setCommands["volume"], "volume should be flushed to new core")
            assertEquals("yes", setCommands["mute"], "mute should be flushed to new core")
            assertEquals("no", setCommands["keepaspect"], "keepaspect should be flushed to new core")
            assertEquals("1.0", setCommands["panscan"], "panscan should be flushed to new core")
            assertEquals("1.5", setCommands["speed"], "speed should be flushed to new core")

            val styleProps = fake.propertySetCalls.associate { it.second to it.third }
            assertEquals("66.00", styleProps["sub-font-size"], "queued subtitle style size should apply to new core")
            assertEquals("#FFFFFF00", styleProps["sub-color"], "queued subtitle style color should apply to new core")

            player.release()
            player.destroyed.get(5, TimeUnit.SECONDS)
            assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
        }
    }

    @Test
    fun releaseDuringNativeWindowWaitCancelsBeforeCreateAndCompletesDestroyed() {
        val nativeWindowEntered = CountDownLatch(1)
        val allowNativeWindowReturn = CountDownLatch(1)

        withAsyncGlobals(
            nativeWindow = {
                nativeWindowEntered.countDown()
                assertTrue(allowNativeWindowReturn.await(10, TimeUnit.SECONDS))
                0x2222L
            },
        ) {
            val fake = AsyncFakeMpv()
            val player = MpvPlayer(fake)
            val ctx = ContextWrapper(null)

            EventQueue.invokeAndWait {
                player.loadPlayer(ctx, false, testLink(), null, null, emptySet(), null, true, false)
            }
            assertTrue(nativeWindowEntered.await(5, TimeUnit.SECONDS))

            val pendingDestroyed = player.destroyed
            assertFalse(pendingDestroyed.isDone, "destroyed future must stay pending while init is in flight")

            player.release()
            assertFalse(pendingDestroyed.isDone, "destroyed future must wait until init worker exits")

            allowNativeWindowReturn.countDown()
            pendingDestroyed.get(5, TimeUnit.SECONDS)
            player.destroyed.get(5, TimeUnit.SECONDS)

            assertTrue(fake.createdHandles.isEmpty(), "mpv_create must not be called after release during nativeWindow wait")
            assertFalse(player.isActive())
            assertTrue(fake.useAfterFreeErrors.isEmpty())
        }
    }

    @Test
    fun releaseDuringInitializeDetachesWidDestroysCoreAndCompletesDestroyed() {
        val initEntered = CountDownLatch(1)
        val allowInitFinish = CountDownLatch(1)
        val destroyedLatch = CountDownLatch(1)

        withAsyncGlobals(nativeWindow = { 0x5678L }) {
            val fake = AsyncFakeMpv()
            fake.onInitialize = {
                initEntered.countDown()
                assertTrue(allowInitFinish.await(10, TimeUnit.SECONDS))
                0
            }
            fake.onTerminateDestroy = { destroyedLatch.countDown() }

            val player = MpvPlayer(fake)
            val ctx = ContextWrapper(null)

            EventQueue.invokeAndWait {
                player.loadPlayer(ctx, false, testLink(), null, null, emptySet(), null, true, false)
            }
            assertTrue(initEntered.await(5, TimeUnit.SECONDS))

            val pendingDestroyed = player.destroyed
            player.release()
            assertFalse(pendingDestroyed.isDone, "destroyed must not complete while mpv_initialize is still running")
            assertFalse(destroyedLatch.await(100, TimeUnit.MILLISECONDS), "mpv_terminate_destroy must wait for mpv_initialize")

            allowInitFinish.countDown()
            assertTrue(destroyedLatch.await(5, TimeUnit.SECONDS), "aborted core must be destroyed")
            pendingDestroyed.get(5, TimeUnit.SECONDS)

            val handle = fake.createdHandles.single()
            assertEquals(1, fake.destroyCount(handle), "aborted core must be destroyed exactly once")
            assertTrue(
                fake.propertySetCalls.any { it.first == handle && it.second == "wid" && it.third == "0" },
                "aborted native core must detach wid=0 before terminate_destroy",
            )
            assertFalse(player.isActive(), "aborted core must never be published")
            assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
        }
    }

    @Test
    fun supersededLoadDuringAsyncInitDestroysStaleCoreAndLoadsLatest() {
        val firstInitEntered = CountDownLatch(1)
        val allowFirstInitFinish = CountDownLatch(1)
        val secondLoadfile = CountDownLatch(1)
        val initCount = AtomicInteger(0)

        withAsyncGlobals(nativeWindow = { 0x9999L }) {
            val fake = AsyncFakeMpv()
            fake.onInitialize = {
                if (initCount.incrementAndGet() == 1) {
                    firstInitEntered.countDown()
                    assertTrue(allowFirstInitFinish.await(10, TimeUnit.SECONDS))
                }
                0
            }
            fake.onCommandAsync = { _, args ->
                if (args.firstOrNull() == "loadfile" && args.getOrNull(1) == "https://example.com/second.mp4") {
                    secondLoadfile.countDown()
                }
            }

            val player = MpvPlayer(fake)
            val ctx = ContextWrapper(null)

            EventQueue.invokeAndWait {
                player.loadPlayer(ctx, false, testLink("https://example.com/first.mp4"), null, null, emptySet(), null, true, false)
            }
            assertTrue(firstInitEntered.await(5, TimeUnit.SECONDS))

            // Supersede while first init is blocked in mpv_initialize.
            EventQueue.invokeAndWait {
                player.loadPlayer(ctx, false, testLink("https://example.com/second.mp4"), null, null, emptySet(), null, true, false)
            }
            allowFirstInitFinish.countDown()

            assertTrue(secondLoadfile.await(5, TimeUnit.SECONDS), "second generation should initialize and load second.mp4")
            assertEquals(2, fake.createdHandles.size, "stale core should be discarded and fresh core created for latest generation")
            assertEquals(1, fake.destroyCount(fake.createdHandles[0]), "stale core must be destroyed once")
            assertEquals(0, fake.destroyCount(fake.createdHandles[1]), "latest core must remain active")
            assertFalse(
                fake.commandAsyncCalls.any { it.second.firstOrNull() == "loadfile" && it.second.getOrNull(1) == "https://example.com/first.mp4" },
                "stale first.mp4 load must never reach mpv",
            )

            player.release()
            player.destroyed.get(5, TimeUnit.SECONDS)
            assertEquals(1, fake.destroyCount(fake.createdHandles[1]))
            assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
        }
    }

    @Test
    fun concurrentLoadAndReleaseRacesNeverLeakOrUseAfterFree() {
        withAsyncGlobals(nativeWindow = { 0x7777L }) {
            val ctx = ContextWrapper(null)
            repeat(20) { i ->
                val fake = AsyncFakeMpv()
                val player = MpvPlayer(fake)
                val gate = CountDownLatch(1)
                val t1 = Thread {
                    gate.await()
                    player.loadPlayer(ctx, false, testLink("https://example.com/race-$i.mp4"), null, null, emptySet(), null, true, false)
                }
                val t2 = Thread {
                    gate.await()
                    if (i % 2 == 0) Thread.sleep(1)
                    player.release()
                }
                t1.start()
                t2.start()
                gate.countDown()
                t1.join(5_000)
                t2.join(5_000)
                player.release()
                player.destroyed.get(5, TimeUnit.SECONDS)
                assertTrue(fake.useAfterFreeErrors.isEmpty(), "iteration $i UAF: ${fake.useAfterFreeErrors}")
                for (h in fake.createdHandles) {
                    assertEquals(1, fake.destroyCount(h), "iteration $i leaked or double-destroyed handle $h")
                }
            }
        }
    }

    @Test
    fun subtitleStylerApplyAndApplyUpscalerOffloadWorkOffEdt() {
        withAsyncGlobals(nativeWindow = { 0xABCDL }, upscaler = Upscaler.Fsr) {
            val fake = AsyncFakeMpv()
            val player = MpvPlayer(fake)
            player.initMpvIfNeeded()
            fake.propertySetCalls.clear()
            fake.propertySetThreads.clear()

            val styleApplied = CountDownLatch(1)
            val upscalerApplied = CountDownLatch(1)
            fake.onSetPropertyString = { _, name, _ ->
                if (name == "sub-filter-sdh") styleApplied.countDown()
                if (name == "glsl-shaders") upscalerApplied.countDown()
                0
            }

            val style = com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.getCurrentSavedStyle().copy(
                foregroundColor = 0xFFFFFFFF.toInt(),
                backgroundColor = 0,
                windowColor = 0,
                edgeType = 0,
                edgeColor = 0xFF000000.toInt(),
                font = null,
                elevation = 10,
                fixedTextSize = 25f,
            )

            EventQueue.invokeAndWait {
                SubtitleStyler.prepareFonts()
                SubtitleStyler.apply(player, style)
                player.applyUpscaler()
            }

            assertTrue(styleApplied.await(5, TimeUnit.SECONDS), "SubtitleStyler.apply should complete off EDT")
            assertTrue(upscalerApplied.await(5, TimeUnit.SECONDS), "applyUpscaler should complete off EDT")
            assertTrue(
                fake.propertySetThreads.none { it.second },
                "no mpv_set_property_string from SubtitleStyler.apply or applyUpscaler may run on EDT: ${fake.propertySetThreads}",
            )

            player.release()
            player.destroyed.get(5, TimeUnit.SECONDS)
            assertTrue(fake.useAfterFreeErrors.isEmpty())
        }
    }

    @Test
    fun initMpvIfNeededConfiguresShaderCacheAndCapsHeavyUpscalerInLowEndMode() {
        val prevPerf = Appearance.performance
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            PlaybackGovernor.force(0)
            Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Light

            withAsyncGlobals(nativeWindow = { 0xCAFE1L }, upscaler = Upscaler.Anime4kA) {
                val fake = AsyncFakeMpv()
                val player = MpvPlayer(fake)
                assertTrue(player.initMpvIfNeeded())

                val opts = fake.optionSetCalls.associate { it.second to it.third }
                assertEquals("yes", opts["gpu-shader-cache"])
                val cacheDirPath = opts["gpu-shader-cache-dir"]
                assertTrue(!cacheDirPath.isNullOrBlank(), "gpu-shader-cache-dir must be configured")
                val cacheDir = java.io.File(cacheDirPath)
                assertTrue(cacheDir.isDirectory && cacheDir.canWrite(), "shader cache dir must exist and be writable: $cacheDir")
                assertTrue(
                    cacheDir.toPath().normalize().startsWith(com.lagradost.desktop.runtime.AndroidRuntime.dataDir.toPath().normalize()),
                    "shader cache dir must live under AndroidRuntime.dataDir",
                )

                // Low-end mode caps Anime4kA to Sharp (no Anime4K GLSL shaders) without mutating saved preference
                assertEquals("spline36", opts["scale"])
                assertEquals("", opts["glsl-shaders"], "Low-end mode must not load Anime4K GLSL shaders")
                assertEquals(Upscaler.Anime4kA, Appearance.upscaler, "Saved Appearance.upscaler must stay Anime4kA")

                player.release()
                player.destroyed.get(5, TimeUnit.SECONDS)
            }

            // Full mode preserves Anime4K GLSL shaders
            Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Full
            withAsyncGlobals(nativeWindow = { 0xCAFE2L }, upscaler = Upscaler.Anime4kA) {
                val fake = AsyncFakeMpv()
                val player = MpvPlayer(fake)
                assertTrue(player.initMpvIfNeeded())

                val opts = fake.optionSetCalls.associate { it.second to it.third }
                assertTrue(opts["glsl-shaders"].orEmpty().contains("Anime4K_"), "Full mode must keep Anime4K shaders")

                player.release()
                player.destroyed.get(5, TimeUnit.SECONDS)
            }
        } finally {
            PlaybackGovernor.force(0)
            Appearance.performance = prevPerf
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }

    @Test
    fun applyUpscalerSkipsUnchangedKeysOnSameCoreAndResetsOnNewCore() {
        val prevPerf = Appearance.performance
        val prevApi = com.lagradost.desktop.platform.Graphics.api
        val prevFellBack = com.lagradost.desktop.platform.Graphics.fellBack
        val prevNote = com.lagradost.desktop.platform.Graphics.note
        try {
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest("DIRECT3D", didFallBack = false)
            PlaybackGovernor.force(0)
            Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Full

            withAsyncGlobals(nativeWindow = { 0xBEEF1L }, upscaler = Upscaler.Off) {
                val fake = AsyncFakeMpv()
                val player = MpvPlayer(fake)
                assertTrue(player.initMpvIfNeeded())
                fake.propertySetCalls.clear()

                // First apply sets all 6 keys
                player.applyUpscaler(Upscaler.Anime4kA)
                assertEquals(6, fake.propertySetCalls.size)

                // Re-applying the same mode skips all unchanged keys
                fake.propertySetCalls.clear()
                player.applyUpscaler(Upscaler.Anime4kA)
                assertEquals(emptyList(), fake.propertySetCalls)

                // Stepping from Anime4kA -> Fsr only changes glsl-shaders
                fake.propertySetCalls.clear()
                player.applyUpscaler(Upscaler.Fsr)
                assertEquals(listOf("glsl-shaders"), fake.propertySetCalls.map { it.second })

                // Stepping from Fsr -> Sharp only clears glsl-shaders
                fake.propertySetCalls.clear()
                player.applyUpscaler(Upscaler.Sharp)
                assertEquals(listOf("glsl-shaders" to ""), fake.propertySetCalls.map { it.second to it.third })

                // Stepping from Sharp -> Off updates the 5 filter keys and skips unchanged glsl-shaders=""
                fake.propertySetCalls.clear()
                player.applyUpscaler(Upscaler.Off)
                assertEquals(
                    setOf("scale", "cscale", "dscale", "correct-downscaling", "sigmoid-upscaling"),
                    fake.propertySetCalls.map { it.second }.toSet(),
                )

                // After release + new core, tracked keys reset so apply writes all 6 keys again
                player.release()
                player.destroyed.get(5, TimeUnit.SECONDS)
                assertTrue(player.initMpvIfNeeded())
                fake.propertySetCalls.clear()
                player.applyUpscaler(Upscaler.Off)
                assertEquals(6, fake.propertySetCalls.size)

                player.release()
                player.destroyed.get(5, TimeUnit.SECONDS)
            }
        } finally {
            PlaybackGovernor.force(0)
            Appearance.performance = prevPerf
            com.lagradost.desktop.platform.Graphics.setRuntimeStateForTest(prevApi, prevFellBack, prevNote)
        }
    }
}
