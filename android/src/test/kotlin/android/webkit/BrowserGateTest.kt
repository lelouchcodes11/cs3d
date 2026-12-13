package android.webkit

import com.lagradost.desktop.runtime.web.BrowserRuntimePolicy
import com.lagradost.desktop.runtime.web.WebRuntime
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BrowserGateTest {
    private val previousPolicyProvider = WebRuntime.policyProvider

    @BeforeTest
    fun setUp() {
        BrowserGate.resetForTest()
    }

    @AfterTest
    fun tearDown() {
        BrowserGate.resetForTest()
        WebRuntime.policyProvider = previousPolicyProvider
    }

    @Test
    fun lowEndModeLimitsBrowserGateToTwoConcurrentWebViews() {
        WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = true) }
        assertEquals(2, BrowserGate.limit())

        val started = AtomicInteger(0)
        repeat(4) { BrowserGate.enter { started.incrementAndGet() } }
        assertEquals(2, started.get())

        BrowserGate.leave()
        assertEquals(3, started.get())

        BrowserGate.leave()
        assertEquals(4, started.get())

        repeat(2) { BrowserGate.leave() }
    }

    @Test
    fun normalModeAllowsFiveConcurrentWebViews() {
        WebRuntime.policyProvider = { BrowserRuntimePolicy(lowEnd = false) }
        assertEquals(5, BrowserGate.limit())

        val started = AtomicInteger(0)
        repeat(6) { BrowserGate.enter { started.incrementAndGet() } }
        assertEquals(5, started.get())

        BrowserGate.leave()
        assertEquals(6, started.get())

        repeat(5) { BrowserGate.leave() }
    }
}
