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

    @Test
    fun markFailedPublishesNoticeImmediatelyForActiveHostOnly() {
        val activeHost = "active-timeout.example"
        val inactiveHost = "inactive-timeout.example"
        CloudflareGate.activeApis = { setOf("ActiveExt") }
        CloudflareGate.apisOfHost = { host ->
            when (host.lowercase()) {
                activeHost -> setOf("ActiveExt")
                inactiveHost -> setOf("InactiveExt")
                else -> emptySet()
            }
        }

        CloudflareGate.markFailed(inactiveHost)
        assertNull(CloudflareGate.activeNotice, "Inactive extension timeout must stay silent")
        assertNull(CloudflareGate.phaseOf(inactiveHost))

        CloudflareGate.markFailed(activeHost)
        val notice = CloudflareGate.activeNotice
        assertNotNull(notice, "First-attempt timeout for active extension must publish notice immediately")
        assertEquals(activeHost, notice.host)
        assertEquals(CloudflareGate.NoticeReason.FAILED_COOLDOWN, notice.reason)
        assertEquals(CloudflareGate.Phase.BLOCKED, CloudflareGate.phaseOf(activeHost))
    }

    @Test
    fun clearRetryCooldownsClearsCaptchaQuietInMemoryAndOnDisk() {
        val prevDataDir = if (com.lagradost.desktop.runtime.AndroidRuntime.isInitialized) {
            com.lagradost.desktop.runtime.AndroidRuntime.dataDir
        } else null
        val tempDir = java.nio.file.Files.createTempDirectory("captcha-quiet-test").toFile()
        try {
            com.lagradost.desktop.runtime.AndroidRuntime.init(tempDir)
            val ext = "GoTaku.2137779647.cs3"
            CaptchaQuiet.markShown(ext)
            assertTrue(CaptchaQuiet.recentlyShown(ext))

            val propsFile = java.io.File(tempDir, "captcha_shown.properties")
            assertTrue(propsFile.isFile, "captcha_shown.properties should be written on disk")
            val before = java.util.Properties().apply { propsFile.inputStream().use { load(it) } }
            assertTrue(before.containsKey(CaptchaQuiet.keyOf(ext)))

            CloudflareGate.clearRetryCooldowns()

            assertFalse(CaptchaQuiet.recentlyShown(ext), "CaptchaQuiet in-memory state must be cleared")
            val after = java.util.Properties().apply { propsFile.inputStream().use { load(it) } }
            assertTrue(after.isEmpty, "captcha_shown.properties on disk must be empty after clearRetryCooldowns")
        } finally {
            if (prevDataDir != null) {
                com.lagradost.desktop.runtime.AndroidRuntime.init(prevDataDir)
            }
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun keepsOpeningToastPointsToNetworkAndSecuritySettingsPath() {
        val prevHost = com.lagradost.desktop.runtime.AndroidRuntime.host
        val toasts = mutableListOf<String>()
        com.lagradost.desktop.runtime.AndroidRuntime.host = object : com.lagradost.desktop.runtime.UiHost by com.lagradost.desktop.runtime.UiHost.Headless {
            override fun showToast(message: CharSequence, long: Boolean) {
                toasts.add(message.toString())
            }
        }
        try {
            assertFalse(CloudflareGate.keepsOpening())
            assertFalse(CloudflareGate.keepsOpening())
            assertTrue(CloudflareGate.keepsOpening())

            assertEquals(1, toasts.size)
            assertTrue(
                toasts.single().contains("Settings > Advanced > Network and security > Pass Cloudflare checks"),
                "Expected updated Settings path in toast, got: ${toasts.single()}",
            )
            assertFalse(
                toasts.single().contains("Settings > General > Pass Cloudflare checks"),
                "Toast must not reference obsolete Settings > General path",
            )
        } finally {
            com.lagradost.desktop.runtime.AndroidRuntime.host = prevHost
        }
    }

    @Test
    fun jcefInitFailedNoticeSetsFailedPhaseAndDistinguishesFromWebView2() {
        assertEquals(CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED, CloudflareGate.browserInitFailureReason(usesWebView2 = true))
        assertEquals(CloudflareGate.NoticeReason.JCEF_INIT_FAILED, CloudflareGate.browserInitFailureReason(usesWebView2 = false))

        assertTrue(CloudflareGate.publishNotice("linux-site.example", CloudflareGate.NoticeReason.JCEF_INIT_FAILED, "libcef.so missing"))
        val notice = CloudflareGate.activeNotice
        assertNotNull(notice)
        assertEquals(CloudflareGate.NoticeReason.JCEF_INIT_FAILED, notice.reason)
        assertEquals("libcef.so missing", notice.detail)
        assertEquals(CloudflareGate.Phase.FAILED, CloudflareGate.phaseOf("linux-site.example"))
    }
}
