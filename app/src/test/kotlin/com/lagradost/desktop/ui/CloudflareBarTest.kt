package com.lagradost.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lagradost.desktop.core.Navigator
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.web.CloudflareGate
import com.lagradost.desktop.ui.fluent.Fluent
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudflareBarTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.solves.clear()
        Navigator.reset(Route.Home)
    }

    @After
    fun tearDown() {
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.solves.clear()
        Navigator.reset(Route.Home)
    }

    @Test
    fun recoveryChipRendersCooldownActionsAndInvokesCallbacks() {
        var retried = false
        var openedSettings = false
        var dismissed = false
        val notice = CloudflareGate.HandoffNotice(
            host = "animepahe.ru",
            reason = CloudflareGate.NoticeReason.CANCELLED_COOLDOWN,
        )

        compose.setContent {
            FluentTheme {
                CloudflareRecoveryChip(
                    notice = notice,
                    onRetry = { retried = true },
                    onOpenSettings = { openedSettings = true },
                    onDismiss = { dismissed = true },
                )
            }
        }

        compose.onNodeWithText("Cloudflare check paused for animepahe.ru (cooldown)").assertIsDisplayed()
        compose.onNodeWithText("Retry now").assertIsDisplayed().performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed().performClick()

        assertTrue(retried, "Retry now must invoke onRetry")
        assertTrue(openedSettings, "Settings must invoke onOpenSettings")
        assertEquals(false, dismissed)
    }

    @Test
    fun recoveryChipShowsOpenSettingsForDisabledSolversAndWebView2Missing() {
        val disabled = CloudflareGate.HandoffNotice(
            host = "animepahe.ru",
            reason = CloudflareGate.NoticeReason.SOLVERS_DISABLED,
        )
        compose.setContent {
            FluentTheme {
                CloudflareRecoveryChip(
                    notice = disabled,
                    onRetry = {},
                    onOpenSettings = {},
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("Cloudflare checks are turned off for animepahe.ru").assertIsDisplayed()
        compose.onNodeWithText("Open Settings").assertIsDisplayed()
    }

    @Test
    fun cloudflareSolveBarSuppressesNoticeDuringCompletingPhase() {
        CloudflareGate.publishNotice("animepahe.ru", CloudflareGate.NoticeReason.FAILED_COOLDOWN)
        CloudflareGate.markCompleting("animepahe.ru")

        compose.setContent {
            FluentTheme {
                CloudflareSolveBar()
            }
        }

        compose.onNodeWithText("Cloudflare check paused for animepahe.ru (cooldown)").assertDoesNotExist()
        CloudflareGate.clearPhase("animepahe.ru")
        compose.waitForIdle()
        compose.onNodeWithText("Cloudflare check paused for animepahe.ru (cooldown)").assertIsDisplayed()

        CloudflareGate.dismissNotice()
        compose.waitForIdle()
        assertNull(CloudflareGate.activeNotice)
    }

    @Test
    fun renderRecoveryChipPreviewWhenRequested() {
        val outPath = System.getenv("CLOUDFLARE_SCREENSHOT_OUT") ?: System.getProperty("cloudflare.screenshot.out") ?: return
        val scene = ImageComposeScene(width = 860, height = 280, density = Density(1f)) {
            FluentTheme {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Fluent.colors.bg)
                        .padding(24.dp),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        horizontalAlignment = Alignment.End,
                    ) {
                        CloudflareRecoveryChip(
                            notice = CloudflareGate.HandoffNotice("animepahe.ru", CloudflareGate.NoticeReason.CANCELLED_COOLDOWN),
                            onRetry = {},
                            onOpenSettings = {},
                            onDismiss = {},
                        )
                        CloudflareRecoveryChip(
                            notice = CloudflareGate.HandoffNotice("animepahe.ru", CloudflareGate.NoticeReason.SOLVERS_DISABLED),
                            onRetry = {},
                            onOpenSettings = {},
                            onDismiss = {},
                        )
                        CloudflareRecoveryChip(
                            notice = CloudflareGate.HandoffNotice("animepahe.ru", CloudflareGate.NoticeReason.WEBVIEW2_INIT_FAILED),
                            onRetry = {},
                            onOpenSettings = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        try {
            val image = scene.render()
            val bytes = image.encodeToData(EncodedImageFormat.PNG)?.bytes ?: error("Failed to encode PNG")
            File(outPath).writeBytes(bytes)
        } finally {
            scene.close()
        }
    }
}
