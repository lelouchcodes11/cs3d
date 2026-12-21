package com.lagradost.desktop

import com.lagradost.cloudstream3.ui.subtitles.subtitleLanguage
import com.lagradost.desktop.net.RepositoryIndex
import com.lagradost.desktop.ui.screens.player.EnterPromptAction
import com.lagradost.desktop.ui.screens.player.enterPromptAction
import com.lagradost.desktop.ui.screens.player.showNextPrompt
import kotlin.test.*

class PlaybackReportsTest {
    @Test fun subtitleSettingsAcceptBothStorageFormats() {
        listOf(null, "", "None", "\"None\"", "\"\"").forEach { assertEquals("", subtitleLanguage(it)) }
        assertEquals("tr", subtitleLanguage("tr"))
        assertEquals("pt-BR", subtitleLanguage("\"pt-BR\""))
    }

    @Test fun nextEpisodeShortcutUsesVisibleTimeRange() {
        assertFalse(showNextPrompt(0, 0))
        assertFalse(showNextPrompt(50000, 24999))
        assertTrue(showNextPrompt(50000, 25000))
        assertTrue(showNextPrompt(50000, 49999))
        assertFalse(showNextPrompt(50000, 50000))
    }

    @Test fun enterPromptCoversStampsAndNextEpisodeWithHiddenControls() {
        assertEquals(
            EnterPromptAction.SkipStamp,
            enterPromptAction(hasStamp = true, hasNext = true, durationMs = 50000, positionMs = 40000, pip = false, overlayOpen = false, keyboardNav = false, rootFocused = false, controlsVisible = true),
        )
        assertEquals(
            EnterPromptAction.NextEpisode,
            enterPromptAction(hasStamp = false, hasNext = true, durationMs = 50000, positionMs = 40000, pip = false, overlayOpen = false, keyboardNav = true, rootFocused = false, controlsVisible = false),
        )
        assertNull(
            enterPromptAction(hasStamp = true, hasNext = true, durationMs = 50000, positionMs = 40000, pip = false, overlayOpen = false, keyboardNav = true, rootFocused = false, controlsVisible = true),
        )
        assertNull(
            enterPromptAction(hasStamp = true, hasNext = true, durationMs = 50000, positionMs = 40000, pip = true, overlayOpen = false, keyboardNav = false, rootFocused = true, controlsVisible = false),
        )
        assertNull(
            enterPromptAction(hasStamp = true, hasNext = true, durationMs = 50000, positionMs = 40000, pip = false, overlayOpen = true, keyboardNav = false, rootFocused = true, controlsVisible = false),
        )
    }

    @Suppress("DEPRECATION_ERROR")
    @Test fun otherSourcesRequireAnUnambiguousEpisodeAndSeason() {
        val one = com.lagradost.cloudstream3.Episode(data = "one", season = 1, episode = 2)
        val two = one.copy(data = "two", season = 2)
        val sources = com.lagradost.desktop.ui.screens.player.OtherSources
        assertEquals("two", sources.episodeData(listOf(one, two), 2, 2))
        assertNull(sources.episodeData(listOf(one, one), 2, 1))
        assertNull(sources.episodeData(listOf(one), 2, 2))
    }

    @Test fun skipAllMutesBothWindowPathsButAllowsHiddenChecks() {
        val runtime = com.lagradost.desktop.runtime.AndroidRuntime
        if (!runtime.isInitialized || DesktopBootstrap.activityOrNull() == null) {
            DesktopBootstrap.init(kotlin.io.path.createTempDirectory("cf-gate-test").toFile())
        }
        val windows = com.lagradost.desktop.net.CheckWindow
        val gate = com.lagradost.desktop.runtime.web.CloudflareGate
        val previous = windows.popupsEnabled
        val solving = gate.solversOn
        val previousPolicy = gate.windowsAllowed
        try {
            gate.windowsAllowed = com.lagradost.desktop.net.ActiveProviders::allowWindows
            windows.setPopupsEnabled(true)
            windows.skipAll()
            assertFalse(gate.allowsWindowFor("example.org"))
            assertFalse(gate.allowsDialogFor(emptySet(), "test"))
            assertTrue(windows.skippedForSession)
            assertEquals(solving, gate.solversOn)
            windows.setPopupsEnabled(false)
            assertFalse(windows.skippedForSession)
            assertFalse(gate.windowsAllowed())
            windows.setPopupsEnabled(true)
            assertTrue(gate.windowsAllowed())
        } finally {
            gate.windowsAllowed = previousPolicy
            windows.setPopupsEnabled(previous)
        }
    }

    @Test fun mixedIndexDoesNotDuplicateOrAcceptLocalFiles() {
        assertEquals(listOf("https://a.example", "https://b.example"), RepositoryIndex.parse(
            """[{"url":"https://a.example","verified":true},"https://b.example",null,{},"file:///x","https://a.example"]"""))
    }

    @Test fun seenStExtractorRegisteredAndSkipTypeAccessibleFromShared() {
        assertTrue(com.lagradost.cloudstream3.utils.extractorApis.any { it is com.lagradost.cloudstream3.extractors.SeenSt })
        assertEquals(
            setOf("Opening", "Ending", "Recap", "MixedOpening", "MixedEnding", "Credits", "Intro", "Preview"),
            com.lagradost.cloudstream3.utils.videoskip.SkipType.entries.map { it.name }.toSet(),
        )
    }

    @Test fun defaultClientWrapsNonIoExceptionFromExtensionInterceptor() {
        val runtime = com.lagradost.desktop.runtime.AndroidRuntime
        if (!runtime.isInitialized || DesktopBootstrap.activityOrNull() == null) {
            DesktopBootstrap.init(kotlin.io.path.createTempDirectory("req-guard-test").toFile())
        }
        val client = com.lagradost.cloudstream3.network.buildDefaultClient(DesktopBootstrap.activity)
            .newBuilder()
            .addInterceptor { throw IllegalStateException("broken extension interceptor") }
            .build()
        val thrown = assertFailsWith<java.io.IOException> {
            client.newCall(okhttp3.Request.Builder().url("https://example.invalid/").build()).execute()
        }
        assertTrue(thrown.cause is IllegalStateException)
    }
}
