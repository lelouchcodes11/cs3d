package com.lagradost.desktop

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StagedBootstrapGatingTest {

    @Test
    fun nativeLinksQueuesBeforeEngineReadyAndDrainsInOrder() {
        val engineReady = AtomicBoolean(false)
        val opened = mutableListOf<String>()
        try {
            NativeLinks.resetForTest()
            NativeLinks.isEngineReadyForTest = { engineReady.get() }
            NativeLinks.openHandlerForTest = { opened += it }

            NativeLinks.open("cloudstreamapp://first")
            NativeLinks.open("cloudstreamrepo://second")
            assertTrue(opened.isEmpty(), "Links must queue while engineReady is incomplete")

            engineReady.set(true)
            NativeLinks.drainPending()
            assertEquals(listOf("cloudstreamapp://first", "cloudstreamrepo://second"), opened)

            NativeLinks.open("csshare:third")
            assertEquals(listOf("cloudstreamapp://first", "cloudstreamrepo://second", "csshare:third"), opened)
        } finally {
            NativeLinks.openHandlerForTest = null
            NativeLinks.isEngineReadyForTest = null
            NativeLinks.resetForTest()
        }
    }
}
