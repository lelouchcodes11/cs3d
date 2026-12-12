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
import com.lagradost.cloudstream3.newMovieSearchResponse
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
        Navigator.clearRetryHandlers()
        Navigator.reset(Route.Home)
        java.awt.EventQueue.invokeAndWait {}
    }

    @After
    fun tearDown() {
        CloudflareGate.clearRetryCooldowns()
        CloudflareGate.solves.clear()
        Navigator.clearRetryHandlers()
        Navigator.reset(Route.Home)
        java.awt.EventQueue.invokeAndWait {}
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
    fun recoveryChipShowsChromiumCopyForJcefInitFailedInsteadOfWebView2() {
        var retried = false
        var openedSettings = false
        val jcefNotice = CloudflareGate.HandoffNotice(
            host = "www.animepahe.ru",
            reason = CloudflareGate.NoticeReason.JCEF_INIT_FAILED,
            detail = "libcef.so missing",
        )
        val message = recoveryChipMessage(jcefNotice)
        assertEquals("Embedded browser (Chromium) failed to start for animepahe.ru", message)
        assertTrue(!message.contains("WebView2", ignoreCase = true), "JCEF notice must not mention WebView2: $message")

        compose.setContent {
            FluentTheme {
                CloudflareRecoveryChip(
                    notice = jcefNotice,
                    onRetry = { retried = true },
                    onOpenSettings = { openedSettings = true },
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText("Embedded browser (Chromium) failed to start for animepahe.ru").assertIsDisplayed()
        compose.onNodeWithText("Retry now").assertIsDisplayed().performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed().performClick()
        assertTrue(retried, "Retry now must invoke onRetry for JCEF_INIT_FAILED")
        assertTrue(openedSettings, "Settings must invoke onOpenSettings for JCEF_INIT_FAILED")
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
    fun retryNowDispatchesToActiveRouteHandlerAndRespectsCleanup() {
        val searchRoute = Route.Search(query = "naruto", nonce = 42L)
        val detailsRoute = Route.Details(url = "https://animepahe.ru/anime/1", apiName = "AnimePahe", name = "Naruto")
        val sectionRoute = Route.Section(title = "Popular", items = emptyList())
        val counts = mutableMapOf("home" to 0, "search" to 0, "details" to 0, "section" to 0)

        val unregHome = Navigator.registerRetryHandler(Route.Home) { counts["home"] = counts.getValue("home") + 1 }
        val unregSearch = Navigator.registerRetryHandler(searchRoute) { counts["search"] = counts.getValue("search") + 1 }
        val unregDetails = Navigator.registerRetryHandler(detailsRoute) { counts["details"] = counts.getValue("details") + 1 }
        val unregSection = Navigator.registerRetryHandler(sectionRoute) { counts["section"] = counts.getValue("section") + 1 }

        compose.setContent {
            FluentTheme {
                CloudflareSolveBar()
            }
        }

        val cases = listOf(
            Route.Home to "home",
            searchRoute to "search",
            detailsRoute to "details",
            sectionRoute to "section",
        )
        for ((route, key) in cases) {
            Navigator.reset(route)
            java.awt.EventQueue.invokeAndWait {}
            CloudflareGate.publishNotice("animepahe.ru", CloudflareGate.NoticeReason.FAILED_COOLDOWN)
            compose.waitForIdle()

            compose.onNodeWithText("Retry now").assertIsDisplayed().performClick()
            compose.waitForIdle()

            assertNull(CloudflareGate.activeNotice, "Retry now must clear active notice for $key")
            assertEquals(1, counts[key], "Retry now must invoke active route handler for $key")
        }
        assertEquals(mapOf("home" to 1, "search" to 1, "details" to 1, "section" to 1), counts)

        unregSection()
        assertEquals(false, Navigator.retryCurrent(), "Unregistered handler must not be invoked")
        unregHome()
        unregSearch()
        unregDetails()
    }

    @Test
    fun sectionPageRetryResetsPaginationFlagsAndResumesLoadMore() {
        val api = object : com.lagradost.cloudstream3.MainAPI() {
            override var name = "TestExt"
        }
        val firstItem = api.newMovieSearchResponse("First Title", "https://example.test/1", com.lagradost.cloudstream3.TvType.Movie)
        val secondItem = api.newMovieSearchResponse("Second Title", "https://example.test/2", com.lagradost.cloudstream3.TvType.Movie)
        var calls = 0
        val sectionRoute = Route.Section(
            title = "Trending",
            items = listOf(firstItem),
            more = {
                calls++
                if (calls == 1) throw RuntimeException("Cloudflare check timed out")
                listOf(firstItem, secondItem) to false
            },
        )
        Navigator.reset(sectionRoute)
        java.awt.EventQueue.invokeAndWait {}

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    com.lagradost.desktop.ui.screens.common.SectionPage(sectionRoute)
                    CloudflareSolveBar()
                }
            }
        }
        compose.waitForIdle()
        // Initial loadMore threw and set hasMore = false; simulate a Cloudflare cooldown notice and click Retry now
        CloudflareGate.publishNotice("example.test", CloudflareGate.NoticeReason.FAILED_COOLDOWN)
        compose.waitForIdle()

        compose.onNodeWithText("Retry now").assertIsDisplayed().performClick()
        compose.waitUntil(timeoutMillis = 5_000) { calls >= 2 }
        compose.waitForIdle()

        assertTrue(calls >= 2, "SectionPage retry must reset hasMore/empty and invoke loadMore again")
        compose.onNodeWithText("2 titles").assertIsDisplayed()
    }

    @Test
    fun renderRecoveryChipPreviewWhenRequested() {
        val outPath = System.getenv("CLOUDFLARE_SCREENSHOT_OUT") ?: System.getProperty("cloudflare.screenshot.out") ?: return
        val scene = ImageComposeScene(width = 860, height = 340, density = Density(1f)) {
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
                        CloudflareRecoveryChip(
                            notice = CloudflareGate.HandoffNotice("animepahe.ru", CloudflareGate.NoticeReason.JCEF_INIT_FAILED),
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
