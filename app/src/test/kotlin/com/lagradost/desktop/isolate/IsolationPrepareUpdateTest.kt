package com.lagradost.desktop.isolate

import com.lagradost.desktop.dex.DexCache
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class IsolationPrepareUpdateTest {
    @AfterTest
    fun tearDown() {
        Isolation.sandboxedPathLookup = Isolation::sandboxedPathFor
        Isolation.workerPrepareHook = { path -> IsolatedHost.prepare(path) }
        Isolation.hostPrepareHook = { file -> DexCache.jarFor(file) }
    }

    @Test
    fun sandboxedUpdateRunsOnlyWorkerPrepareAndSkipsHostDexCache() = runBlocking {
        val workerCalls = AtomicInteger(0)
        val hostCalls = AtomicInteger(0)
        val fakeNewFile = File("/tmp/fake-update-sandboxed.cs3")

        Isolation.sandboxedPathLookup = { oldPath -> oldPath }
        Isolation.workerPrepareHook = { workerCalls.incrementAndGet() }
        Isolation.hostPrepareHook = {
            hostCalls.incrementAndGet()
            it
        }

        Isolation.prepareUpdate("/tmp/old-sandboxed.cs3", fakeNewFile)

        assertEquals(1, workerCalls.get(), "sandboxed update must invoke worker prepare once")
        assertEquals(0, hostCalls.get(), "sandboxed update must never invoke host DexCache.jarFor()")
    }

    @Test
    fun inAppUpdateRunsOnlyHostDexCacheAndSkipsWorkerPrepare() = runBlocking {
        val workerCalls = AtomicInteger(0)
        val hostCalls = AtomicInteger(0)
        val fakeNewFile = File("/tmp/fake-update-inapp.cs3")

        Isolation.sandboxedPathLookup = { null }
        Isolation.workerPrepareHook = { workerCalls.incrementAndGet() }
        Isolation.hostPrepareHook = {
            hostCalls.incrementAndGet()
            it
        }

        Isolation.prepareUpdate("/tmp/old-inapp.cs3", fakeNewFile)

        assertEquals(0, workerCalls.get(), "in-app update must not invoke worker prepare")
        assertEquals(1, hostCalls.get(), "in-app update must invoke host DexCache.jarFor() once")
    }
}
