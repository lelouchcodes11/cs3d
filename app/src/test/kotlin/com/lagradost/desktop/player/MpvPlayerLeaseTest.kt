package com.lagradost.desktop.player

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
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
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MpvPlayerLeaseTest {

    private class FakeMpv : Mpv {
        private val nextHandle = AtomicInteger(0)
        private val nextRenderCtx = AtomicInteger(10_000)

        val createdHandles = Collections.synchronizedList(mutableListOf<Pointer>())
        val destroyedHandles = Collections.synchronizedSet(mutableSetOf<Pointer>())
        val destroyCounts = ConcurrentHashMap<Pointer, AtomicInteger>()
        val useAfterFreeErrors = Collections.synchronizedList(mutableListOf<String>())
        val propertyGetCalls = Collections.synchronizedList(mutableListOf<Pair<Pointer, String>>())
        val propertySetCalls = Collections.synchronizedList(mutableListOf<Triple<Pointer, String, String>>())
        val optionSetCalls = Collections.synchronizedList(mutableListOf<Triple<Pointer, String, String>>())
        val commandCalls = Collections.synchronizedList(mutableListOf<Pair<Pointer, List<String?>>>())
        val commandAsyncCalls = Collections.synchronizedList(mutableListOf<Pair<Pointer, List<String?>>>())
        val renderParamsReceived = Collections.synchronizedList(mutableListOf<Pointer>())
        val renderParamSnapshots = Collections.synchronizedList(mutableListOf<List<Pair<Int, Long>>>())
        val getInfoParamsReceived = Collections.synchronizedList(mutableListOf<Mpv.RenderParam>())

        @Volatile var onInitialize: ((Pointer) -> Int)? = null
        @Volatile var onGetPropertyString: ((Pointer, String) -> Pointer?)? = null
        @Volatile var onSetPropertyString: ((Pointer, String, String) -> Int)? = null
        @Volatile var onWaitEvent: ((Pointer, Double) -> Pointer?)? = null
        @Volatile var onTerminateDestroy: ((Pointer) -> Unit)? = null
        @Volatile var onRenderContextGetInfo: ((Pointer, Mpv.RenderParam) -> Int)? = null
        @Volatile var onGetTimeUs: ((Pointer) -> Long)? = null

        private fun checkAlive(ctx: Pointer, op: String) {
            if (ctx in destroyedHandles) {
                useAfterFreeErrors.add("$op called on destroyed handle $ctx")
            }
        }

        fun allocateCString(value: String): Pointer {
            val bytes = value.toByteArray(Charsets.UTF_8)
            return Memory(bytes.size + 1L).apply {
                write(0, bytes, 0, bytes.size)
                setByte(bytes.size.toLong(), 0)
            }
        }

        fun destroyCount(ctx: Pointer): Int = destroyCounts[ctx]?.get() ?: 0

        override fun mpv_create(): Pointer {
            val ptr = Pointer.createConstant(nextHandle.incrementAndGet().toLong())
            createdHandles.add(ptr)
            return ptr
        }

        override fun mpv_initialize(ctx: Pointer): Int {
            checkAlive(ctx, "mpv_initialize")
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
            commandCalls.add(ctx to args.toList())
            return 0
        }

        override fun mpv_command_async(ctx: Pointer, reply_userdata: Long, args: Array<String?>): Int {
            checkAlive(ctx, "mpv_command_async(${args.firstOrNull()})")
            commandAsyncCalls.add(ctx to args.toList())
            return 0
        }

        override fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
            checkAlive(ctx, "mpv_set_property($name)")
            return 0
        }

        override fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int {
            checkAlive(ctx, "mpv_set_property_string($name=$data)")
            propertySetCalls.add(Triple(ctx, name, data))
            return onSetPropertyString?.invoke(ctx, name, data) ?: 0
        }

        override fun mpv_get_property_string(ctx: Pointer, name: String): Pointer? {
            checkAlive(ctx, "mpv_get_property_string($name)")
            propertyGetCalls.add(ctx to name)
            return onGetPropertyString?.invoke(ctx, name)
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
            return onWaitEvent?.invoke(ctx, timeout) ?: run {
                Thread.sleep(5)
                null
            }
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

        override fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int {
            renderParamsReceived.add(params)
            val entries = mutableListOf<Pair<Int, Long>>()
            for (i in 0 until 6) {
                val type = params.getInt(i * 16L)
                val dataPtr = params.getPointer(i * 16L + 8L)
                val dataAddr = if (dataPtr == null) 0L else Pointer.nativeValue(dataPtr)
                entries.add(type to dataAddr)
                if (type == Mpv.MPV_RENDER_PARAM_INVALID) break
            }
            renderParamSnapshots.add(entries)
            return 0
        }

        override fun mpv_render_context_free(ctx: Pointer) {}

        override fun mpv_render_context_get_info(ctx: Pointer, param: Mpv.RenderParam): Int {
            getInfoParamsReceived.add(param)
            return onRenderContextGetInfo?.invoke(ctx, param) ?: 0
        }

        override fun mpv_get_time_us(ctx: Pointer): Long {
            checkAlive(ctx, "mpv_get_time_us")
            return onGetTimeUs?.invoke(ctx) ?: 0L
        }
    }

    private fun ensureRuntimeBootstrapped() {
        if (!com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) {
            val dir = java.nio.file.Files.createTempDirectory("mpv-player-lease-test").toFile().apply { deleteOnExit() }
            com.lagradost.desktop.runtime.AndroidRuntime.init(dir)
        }
        if (runCatching { com.lagradost.desktop.runtime.AndroidRuntime.context }.isFailure) {
            com.lagradost.desktop.runtime.AndroidRuntime.startApplication(android.app.Application())
        }
    }

    private fun withPlayerGlobals(
        headless: Boolean = true,
        nativeWindow: (() -> Long)? = null,
        block: () -> Unit,
    ) {
        ensureRuntimeBootstrapped()
        val prevHeadless = MpvPlayer.headless
        val prevNativeWindow = MpvPlayer.nativeWindow
        val prevActive = MpvPlayer.active
        val prevNoProxy = System.getProperty("cloudstream.noproxy")
        try {
            System.setProperty("cloudstream.noproxy", "true")
            MpvPlayer.headless = headless
            MpvPlayer.nativeWindow = nativeWindow
            block()
        } finally {
            if (prevNoProxy == null) System.clearProperty("cloudstream.noproxy")
            else System.setProperty("cloudstream.noproxy", prevNoProxy)
            MpvPlayer.headless = prevHeadless
            MpvPlayer.nativeWindow = prevNativeWindow
            MpvPlayer.active = prevActive
        }
    }

    @Test
    fun terminateDestroyWaitsForInFlightGetPropertyString() = withPlayerGlobals(headless = true) {
        val fake = FakeMpv()
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val destroyedLatch = CountDownLatch(1)

        fake.onGetPropertyString = { _, name ->
            if (name == "slow-prop") {
                entered.countDown()
                assertTrue(allowFinish.await(10, TimeUnit.SECONDS), "test should unblock get_property_string")
                fake.allocateCString("ok-value")
            } else {
                null
            }
        }
        fake.onTerminateDestroy = { destroyedLatch.countDown() }

        val player = MpvPlayer(fake)
        player.initMpvIfNeeded()
        val ctx = fake.createdHandles.single()

        val resultRef = AtomicReference<String?>(null)
        val worker = Thread({
            resultRef.set(player.getMpvPropertyString("slow-prop"))
        }, "test-inflight-get")
        worker.start()

        assertTrue(entered.await(5, TimeUnit.SECONDS), "in-flight mpv_get_property_string should start")

        val releaseStart = System.nanoTime()
        player.release()
        val releaseElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseStart)
        assertTrue(releaseElapsedMs < 2_000L, "release() must return immediately without blocking (took ${releaseElapsedMs}ms)")

        // Give MpvPlayer-Destroy time to reach awaitDrained() and confirm it has not freed ctx yet.
        assertFalse(destroyedLatch.await(150, TimeUnit.MILLISECONDS), "mpv_terminate_destroy must not run while call is in flight")
        assertEquals(0, fake.destroyCount(ctx), "destroy count should remain 0 while call is blocked")
        assertFalse(player.destroyed.isDone, "destroyed future must not complete before core is destroyed")

        // Unblock the in-flight call and confirm teardown completes exactly once afterward.
        allowFinish.countDown()
        worker.join(5_000)
        assertEquals("ok-value", resultRef.get())

        assertTrue(destroyedLatch.await(5, TimeUnit.SECONDS), "mpv_terminate_destroy should run once in-flight call finishes")
        player.destroyed.get(5, TimeUnit.SECONDS)
        assertEquals(1, fake.destroyCount(ctx), "mpv_terminate_destroy should run exactly once")
        assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
    }

    @Test
    fun nativeWindowCanDetachWhileBothTeardownThreadsAreBlocked() = withPlayerGlobals(
        headless = false,
        nativeWindow = { 0x1234L },
    ) {
        val busy = CountDownLatch(2)
        val unblock = CountDownLatch(1)
        val blockers = List(2) {
            val fake = FakeMpv()
            fake.onTerminateDestroy = {
                busy.countDown()
                unblock.await(10, TimeUnit.SECONDS)
                Unit
            }
            MpvPlayer(fake).also { it.initMpvIfNeeded(); it.release() }
        }
        val detached = CountDownLatch(1)
        val target = FakeMpv()
        target.onSetPropertyString = { _, key, value ->
            if (key == "wid" && value == "0") detached.countDown()
            0
        }
        val player = MpvPlayer(target)
        try {
            assertTrue(busy.await(5, TimeUnit.SECONDS))
            player.initMpvIfNeeded()
            player.detachNativeWindow()
            assertTrue(detached.await(3, TimeUnit.SECONDS), "HWND detach waited for unrelated destroys")
        } finally {
            unblock.countDown()
            player.release()
            (blockers + player).forEach { it.destroyed.get(5, TimeUnit.SECONDS) }
        }
    }

    @Test
    fun concurrentDetachNativeWindowAndReleaseNeverSetsWidAfterDestroy() = withPlayerGlobals(
        headless = false,
        nativeWindow = { 0x1234L },
    ) {
        // Part 1: Deterministic blocked detach in flight while release() runs.
        val fake = FakeMpv()
        val detachEntered = CountDownLatch(1)
        val allowDetachFinish = CountDownLatch(1)
        val destroyedLatch = CountDownLatch(1)
        val firstWidCall = AtomicBoolean(true)

        fake.onSetPropertyString = { _, name, value ->
            if (name == "wid" && value == "0" && firstWidCall.compareAndSet(true, false)) {
                detachEntered.countDown()
                assertTrue(allowDetachFinish.await(10, TimeUnit.SECONDS), "test should unblock detach")
            }
            0
        }
        fake.onTerminateDestroy = { destroyedLatch.countDown() }

        val player = MpvPlayer(fake)
        player.initMpvIfNeeded()
        val ctx = fake.createdHandles.single()
        assertTrue(player.native, "core should be native when nativeWindow returns non-zero")

        player.detachNativeWindow()
        assertTrue(detachEntered.await(5, TimeUnit.SECONDS), "MpvPlayer-Detach should enter mpv_set_property_string(wid=0)")

        player.release()
        assertFalse(destroyedLatch.await(150, TimeUnit.MILLISECONDS), "mpv_terminate_destroy must wait for MpvPlayer-Detach")
        assertEquals(0, fake.destroyCount(ctx))

        allowDetachFinish.countDown()
        assertTrue(destroyedLatch.await(5, TimeUnit.SECONDS), "mpv_terminate_destroy should run after detach finishes")
        player.destroyed.get(5, TimeUnit.SECONDS)
        assertEquals(1, fake.destroyCount(ctx))
        assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")

        // Part 2: Repeated concurrent races between detachNativeWindow() and release().
        repeat(25) {
            val raceFake = FakeMpv()
            val racePlayer = MpvPlayer(raceFake)
            racePlayer.initMpvIfNeeded()
            val startGate = CountDownLatch(1)
            val t1 = Thread {
                startGate.await()
                racePlayer.detachNativeWindow()
            }
            val t2 = Thread {
                startGate.await()
                racePlayer.release()
            }
            t1.start()
            t2.start()
            startGate.countDown()
            t1.join(5_000)
            t2.join(5_000)
            racePlayer.destroyed.get(5, TimeUnit.SECONDS)
            assertTrue(raceFake.useAfterFreeErrors.isEmpty(), "race use-after-free: ${raceFake.useAfterFreeErrors}")
        }
    }

    @Test
    fun postReleaseCallsAreNoOpsAndInitMpvIfNeededAllocatesNewCoreWhileOldDrains() = withPlayerGlobals(headless = true) {
        val fake = FakeMpv()
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val core1Destroyed = CountDownLatch(1)
        val core2Destroyed = CountDownLatch(1)

        fake.onGetPropertyString = { ctx, name ->
            if (name == "block-core1") {
                entered.countDown()
                assertTrue(allowFinish.await(10, TimeUnit.SECONDS))
                fake.allocateCString("core1-done")
            } else {
                fake.allocateCString("val-$name-${Pointer.nativeValue(ctx)}")
            }
        }
        fake.onTerminateDestroy = { ctx ->
            if (fake.createdHandles.firstOrNull() == ctx) core1Destroyed.countDown()
            else core2Destroyed.countDown()
        }

        val player = MpvPlayer(fake)
        // Idempotent release before any core exists
        player.release()
        assertTrue(player.destroyed.isDone, "release before init should keep destroyed completed")

        player.initMpvIfNeeded()
        val core1 = fake.createdHandles.single()

        val blocker = Thread { player.getMpvPropertyString("block-core1") }
        blocker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        player.release()
        // Duplicate release is idempotent and does not complete the still-draining core1 future.
        player.release()
        val core1Future = player.destroyed
        assertFalse(core1Future.isDone, "core1 should still be draining")

        fake.propertyGetCalls.clear()
        fake.propertySetCalls.clear()
        fake.commandCalls.clear()
        fake.commandAsyncCalls.clear()

        // Calls after release() must never reach Mpv.
        assertNull(player.getMpvPropertyString("pause"))
        player.setMpvProperty("pause", "yes")
        player.mpvCommand("seek", "10", "relative")
        assertEquals(-1, player.mpvCommandResult("seek", "10", "relative"))
        player.stopFile()

        assertTrue(fake.propertyGetCalls.isEmpty(), "getMpvPropertyString after release must not reach Mpv")
        assertTrue(fake.propertySetCalls.isEmpty(), "setMpvProperty after release must not reach Mpv")
        assertTrue(fake.commandCalls.isEmpty(), "mpvCommand after release must not reach Mpv")
        assertTrue(fake.commandAsyncCalls.isEmpty(), "stopFile after release must not reach Mpv")

        // Re-initializing while core1 is still draining must succeed immediately with a new core.
        player.initMpvIfNeeded()
        assertEquals(2, fake.createdHandles.size, "initMpvIfNeeded should allocate a second core")
        val core2 = fake.createdHandles[1]
        assertNotEquals(core1, core2)
        assertNotNull(player.getMpvPropertyString("sid"))
        assertEquals(core2, fake.propertyGetCalls.last().first, "new calls must target core2")

        // Unblock core1 and confirm core1 destroys cleanly while core2 stays alive.
        allowFinish.countDown()
        blocker.join(5_000)
        assertTrue(core1Destroyed.await(5, TimeUnit.SECONDS), "core1 should destroy after draining")
        core1Future.get(5, TimeUnit.SECONDS)
        assertEquals(1, fake.destroyCount(core1))
        assertEquals(0, fake.destroyCount(core2), "core2 must remain alive")
        assertTrue(player.isActive(), "player should remain active with core2")

        // Finally release core2 cleanly.
        player.release()
        assertTrue(core2Destroyed.await(5, TimeUnit.SECONDS), "core2 should destroy on release")
        player.destroyed.get(5, TimeUnit.SECONDS)
        assertEquals(1, fake.destroyCount(core2))
        assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
    }

    @Test
    fun releaseDuringFileLoadedEventLoopUnwindsWithoutDeadlock() = withPlayerGlobals(headless = true) {
        val fake = FakeMpv()
        val deliveredFileLoaded = AtomicBoolean(false)
        val seekableEntered = CountDownLatch(1)
        val allowSeekableFinish = CountDownLatch(1)
        val destroyedLatch = CountDownLatch(1)

        // Allocate a real JNA MpvEvent struct with MPV_EVENT_FILE_LOADED so eventThread enters its handler.
        val fileLoadedEvent = Mpv.MpvEvent().apply {
            event_id = Mpv.MPV_EVENT_FILE_LOADED
            write()
        }

        fake.onWaitEvent = { _, _ ->
            if (deliveredFileLoaded.compareAndSet(false, true)) {
                fileLoadedEvent.pointer
            } else {
                Thread.sleep(5)
                null
            }
        }
        fake.onGetPropertyString = { _, name ->
            if (name == "seekable") {
                seekableEntered.countDown()
                assertTrue(allowSeekableFinish.await(10, TimeUnit.SECONDS))
                fake.allocateCString("yes")
            } else {
                null
            }
        }
        fake.onTerminateDestroy = { destroyedLatch.countDown() }

        val player = MpvPlayer(fake)
        player.initMpvIfNeeded()
        val ctx = fake.createdHandles.single()

        assertTrue(seekableEntered.await(5, TimeUnit.SECONDS), "eventThread should enter MPV_EVENT_FILE_LOADED query")

        // Calling release() while eventThread is inside MPV_EVENT_FILE_LOADED must not block or deadlock.
        player.release()
        assertFalse(destroyedLatch.await(150, TimeUnit.MILLISECONDS), "destroy must wait while eventThread holds lease")

        allowSeekableFinish.countDown()
        assertTrue(destroyedLatch.await(5, TimeUnit.SECONDS), "eventThread should unwind and destroy should complete without deadlock")
        player.destroyed.get(5, TimeUnit.SECONDS)
        assertEquals(1, fake.destroyCount(ctx))
        assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
    }

    @Test
    fun releaseClearsActiveWithoutClearingNewerPlayer() = withPlayerGlobals(headless = true) {
        MpvPlayer.active = null
        val fake1 = FakeMpv()
        val fake2 = FakeMpv()
        val player1 = MpvPlayer(fake1)
        val player2 = MpvPlayer(fake2)

        assertTrue(player1.initMpvIfNeeded())
        assertSame(player1, MpvPlayer.active, "initMpvIfNeeded should publish active player")

        player1.release()
        assertNull(MpvPlayer.active, "release() should clear active when it matches this player")
        player1.destroyed.get(5, TimeUnit.SECONDS)

        assertTrue(player1.initMpvIfNeeded())
        assertSame(player1, MpvPlayer.active)

        assertTrue(player2.initMpvIfNeeded())
        assertSame(player2, MpvPlayer.active, "newer player should become active")

        player1.release()
        assertSame(player2, MpvPlayer.active, "releasing an older player must not clear a newer active player")
        player1.destroyed.get(5, TimeUnit.SECONDS)

        player2.release()
        assertNull(MpvPlayer.active, "releasing the active player should clear active")
        player2.destroyed.get(5, TimeUnit.SECONDS)
    }

    @Test
    fun abortedInitDoesNotPublishActive() = withPlayerGlobals(headless = true) {
        val existing = MpvPlayer(FakeMpv())
        assertTrue(existing.initMpvIfNeeded())
        assertSame(existing, MpvPlayer.active)

        val initEntered = CountDownLatch(1)
        val allowInitFinish = CountDownLatch(1)
        val fake = FakeMpv()
        fake.onInitialize = {
            initEntered.countDown()
            assertTrue(allowInitFinish.await(10, TimeUnit.SECONDS))
            0
        }

        val abortedPlayer = MpvPlayer(fake)
        val initResult = AtomicReference<Boolean?>(null)
        val worker = Thread({
            initResult.set(abortedPlayer.initMpvIfNeeded())
        }, "test-aborted-init")
        worker.start()

        assertTrue(initEntered.await(5, TimeUnit.SECONDS), "init worker should reach mpv_initialize")
        assertSame(existing, MpvPlayer.active, "MpvPlayer.active must not be overwritten before init finishes")

        abortedPlayer.release()
        allowInitFinish.countDown()
        worker.join(5_000)

        assertEquals(false, initResult.get(), "aborted initMpvIfNeeded should return false")
        assertSame(existing, MpvPlayer.active, "aborted init must not publish active")
        abortedPlayer.destroyed.get(5, TimeUnit.SECONDS)

        existing.release()
        existing.destroyed.get(5, TimeUnit.SECONDS)
        assertNull(MpvPlayer.active)
    }

    @Test
    fun frameRendererReusesJnaBuffersAcrossFrames() = withPlayerGlobals(headless = false, nativeWindow = null) {
        val fake = FakeMpv()
        val nextTargetMpvNs = AtomicReference(0L)
        fake.onRenderContextGetInfo = { _, param ->
            val target = nextTargetMpvNs.get()
            if (target > 0L) {
                param.data?.setLong(8L, target)
            }
            0
        }
        fake.onGetTimeUs = { 1_001_000L } // 1_001_000_000 ns

        val player = MpvPlayer(fake)
        assertTrue(player.initMpvIfNeeded())

        // Frame 1: no target time -> 4 params + zero terminator
        nextTargetMpvNs.set(0L)
        assertTrue(player.frameRenderer.renderFrame(640, 360, 640 * 4, 0x1111_0000L))

        // Frame 2: valid target time (1ms in the past so FramePacer.hold returns immediately) -> 5 params + zero terminator
        nextTargetMpvNs.set(1_000_000_000L)
        assertTrue(player.frameRenderer.renderFrame(640, 360, 640 * 4, 0x2222_0000L))

        // Frame 3: back to no target time -> BLOCK_FOR_TARGET_TIME entry cleared to 0
        nextTargetMpvNs.set(0L)
        assertTrue(player.frameRenderer.renderFrame(640, 360, 640 * 4, 0x3333_0000L))

        assertEquals(3, fake.renderParamsReceived.size)
        val firstPtrAddr = Pointer.nativeValue(fake.renderParamsReceived[0])
        assertEquals(firstPtrAddr, Pointer.nativeValue(fake.renderParamsReceived[1]), "swRenderParams must be reused without per-frame Memory allocation")
        assertEquals(firstPtrAddr, Pointer.nativeValue(fake.renderParamsReceived[2]), "swRenderParams must be reused without per-frame Memory allocation")

        if (FramePacer.enabled) {
            assertEquals(3, fake.getInfoParamsReceived.size)
            assertSame(fake.getInfoParamsReceived[0], fake.getInfoParamsReceived[1], "nextFrameInfoParam must be reused")
            assertSame(fake.getInfoParamsReceived[1], fake.getInfoParamsReceived[2], "nextFrameInfoParam must be reused")
        }

        // Verify param array contents for each frame
        val snap1 = fake.renderParamSnapshots[0]
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_SIZE, snap1[0].first)
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_FORMAT, snap1[1].first)
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_STRIDE, snap1[2].first)
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_POINTER to 0x1111_0000L, snap1[3])
        assertEquals(Mpv.MPV_RENDER_PARAM_INVALID to 0L, snap1[4])

        val snap2 = fake.renderParamSnapshots[1]
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_POINTER to 0x2222_0000L, snap2[3])
        if (FramePacer.enabled) {
            assertEquals(Mpv.MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, snap2[4].first)
            assertEquals(Mpv.MPV_RENDER_PARAM_INVALID to 0L, snap2[5])
        }

        val snap3 = fake.renderParamSnapshots[2]
        assertEquals(Mpv.MPV_RENDER_PARAM_SW_POINTER to 0x3333_0000L, snap3[3])
        assertEquals(Mpv.MPV_RENDER_PARAM_INVALID to 0L, snap3[4])

        player.release()
        player.destroyed.get(5, TimeUnit.SECONDS)
        assertTrue(fake.useAfterFreeErrors.isEmpty(), "unexpected use-after-free: ${fake.useAfterFreeErrors}")
    }

    @Test
    fun resolveDemuxerCacheScalesForAppearanceLight() = withPlayerGlobals(headless = true) {
        val normal = MpvPlayer.resolveDemuxerCache(light = false)
        assertEquals("60", normal.cacheSecs)
        assertEquals("60", normal.readaheadSecs)
        assertEquals("150MiB", normal.maxBytes)
        assertEquals("32MiB", normal.maxBackBytes)

        val lowEnd = MpvPlayer.resolveDemuxerCache(light = true)
        assertEquals("30", lowEnd.cacheSecs)
        assertEquals("30", lowEnd.readaheadSecs)
        assertEquals("48MiB", lowEnd.maxBytes)
        assertEquals("12MiB", lowEnd.maxBackBytes)

        val prevPerformance = com.lagradost.desktop.ui.fluent.Appearance.performance
        try {
            com.lagradost.desktop.ui.fluent.Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Light
            val lowEndFake = FakeMpv()
            val lowEndPlayer = MpvPlayer(lowEndFake)
            assertTrue(lowEndPlayer.initMpvIfNeeded())
            val lowEndOpts = lowEndFake.optionSetCalls.associate { it.second to it.third }
            assertEquals("30", lowEndOpts["cache-secs"])
            assertEquals("30", lowEndOpts["demuxer-readahead-secs"])
            assertEquals("48MiB", lowEndOpts["demuxer-max-bytes"])
            assertEquals("12MiB", lowEndOpts["demuxer-max-back-bytes"])
            lowEndPlayer.release()
            lowEndPlayer.destroyed.get(5, TimeUnit.SECONDS)

            com.lagradost.desktop.ui.fluent.Appearance.performance = com.lagradost.desktop.platform.PerformanceMode.Smooth
            val smoothFake = FakeMpv()
            val smoothPlayer = MpvPlayer(smoothFake)
            assertTrue(smoothPlayer.initMpvIfNeeded())
            val smoothOpts = smoothFake.optionSetCalls.associate { it.second to it.third }
            assertEquals("60", smoothOpts["cache-secs"])
            assertEquals("60", smoothOpts["demuxer-readahead-secs"])
            assertEquals("150MiB", smoothOpts["demuxer-max-bytes"])
            assertEquals("32MiB", smoothOpts["demuxer-max-back-bytes"])
            smoothPlayer.release()
            smoothPlayer.destroyed.get(5, TimeUnit.SECONDS)
        } finally {
            com.lagradost.desktop.ui.fluent.Appearance.performance = prevPerformance
        }
    }
}
