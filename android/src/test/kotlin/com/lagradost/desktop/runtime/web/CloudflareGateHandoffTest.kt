package com.lagradost.desktop.runtime.web

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudflareGateHandoffTest {
    private var prevActiveApis: (() -> Set<String>?)? = null
    private var prevApisOfHost: ((String) -> Set<String>)? = null

    @BeforeTest
    fun setUp() {
        prevActiveApis = CloudflareGate.activeApis
        prevApisOfHost = CloudflareGate.apisOfHost
        CloudflareGate.solversOnOverrideForTest = null
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.resetHandoffForTest()
        CloudflareGate.solves.clear()
    }

    @AfterTest
    fun tearDown() {
        CloudflareGate.solversOnOverrideForTest = null
        CloudflareGate.activeApis = prevActiveApis ?: { null }
        CloudflareGate.apisOfHost = prevApisOfHost ?: { emptySet() }
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.resetHandoffForTest()
        CloudflareGate.solves.clear()
    }

    @Test
    fun phaseTransitionsSuppressProgressChipThroughWindowOpenAndCompleting() {
        val host = "animepahe.ru"
        val solve = CloudflareGate.beginSolve(host) {}
        assertEquals(CloudflareGate.Phase.HIDDEN_SOLVING, CloudflareGate.phaseOf(host))
        assertFalse(CloudflareGate.suppressesProgressChip)

        CloudflareGate.markWindowOpen(host)
        assertEquals(CloudflareGate.Phase.WINDOW_OPEN, CloudflareGate.phaseOf(host))
        assertTrue(CloudflareGate.suppressesProgressChip)

        CloudflareGate.markCompleting(host)
        assertEquals(CloudflareGate.Phase.COMPLETING, CloudflareGate.phaseOf(host))
        assertTrue(CloudflareGate.suppressesProgressChip)

        // Ending the hidden solve while COMPLETING must not prematurely clear COMPLETING
        CloudflareGate.endSolve(solve)
        assertEquals(CloudflareGate.Phase.COMPLETING, CloudflareGate.phaseOf(host))
        assertTrue(CloudflareGate.suppressesProgressChip)

        CloudflareGate.clearPhase(host)
        assertNull(CloudflareGate.phaseOf(host))
        assertFalse(CloudflareGate.suppressesProgressChip)
    }

    @Test
    fun allowsSolvingPublishesDeduplicatedNoticesForActiveExtensionsOnly() {
        val activeHost = "active-site.example"
        val inactiveHost = "background-site.example"
        CloudflareGate.activeApis = { setOf("ActiveExt") }
        CloudflareGate.apisOfHost = { host ->
            when (host.lowercase()) {
                activeHost -> setOf("ActiveExt")
                inactiveHost -> setOf("InactiveExt")
                else -> emptySet()
            }
        }

        // 1. Disabled solvers: silent for inactive extension, notice for active extension
        CloudflareGate.solversOnOverrideForTest = false
        assertFalse(CloudflareGate.allowsSolving(inactiveHost))
        assertNull(CloudflareGate.activeNotice, "Inactive background extension must not publish a notice")
        assertNull(CloudflareGate.phaseOf(inactiveHost))

        assertFalse(CloudflareGate.allowsSolving(activeHost))
        val disabledNotice = CloudflareGate.activeNotice
        assertNotNull(disabledNotice)
        assertEquals(activeHost, disabledNotice.host)
        assertEquals(CloudflareGate.NoticeReason.SOLVERS_DISABLED, disabledNotice.reason)
        assertEquals(CloudflareGate.Phase.BLOCKED, CloudflareGate.phaseOf(activeHost))

        // Dismissed notice is not resurrected by repeated requests for the same host and reason
        CloudflareGate.dismissNotice()
        assertNull(CloudflareGate.activeNotice)
        assertFalse(CloudflareGate.allowsSolving(activeHost))
        assertNull(CloudflareGate.activeNotice, "Deduplicated notice must stay dismissed for repeated requests")

        // 2. Cancelled cooldown
        CloudflareGate.solversOnOverrideForTest = true
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.cancelledByUser(activeHost)
        assertFalse(CloudflareGate.allowsSolving(activeHost))
        assertEquals(CloudflareGate.NoticeReason.CANCELLED_COOLDOWN, CloudflareGate.activeNotice?.reason)

        // 3. Failed cooldown
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.markFailed(activeHost)
        assertFalse(CloudflareGate.allowsSolving(activeHost))
        assertEquals(CloudflareGate.NoticeReason.FAILED_COOLDOWN, CloudflareGate.activeNotice?.reason)
        assertEquals(CloudflareGate.Phase.BLOCKED, CloudflareGate.phaseOf(activeHost))

        // 4. Clearing retry cooldowns resets state and allows solving again
        CloudflareGate.clearRetryCooldowns()
        assertNull(CloudflareGate.activeNotice)
        assertNull(CloudflareGate.phaseOf(activeHost))
        assertTrue(CloudflareGate.allowsSolving(activeHost))
    }
}
