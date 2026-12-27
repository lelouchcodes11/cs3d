package com.lagradost.desktop.ui.screens.player

import com.lagradost.cloudstream3.ui.player.DisplayLink
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.PlayerGeneratorViewModel
import com.lagradost.cloudstream3.ui.player.VideoLink
import com.lagradost.cloudstream3.ui.result.SyncViewModel
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.net.StreamPing
import com.lagradost.desktop.runtime.AndroidRuntime
import java.awt.EventQueue
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerSessionSourceConcurrencyTest {
    private val previousHosts = PrivateNetworkGuard.testAllowedHosts

    @BeforeTest
    fun allowFixture() {
        PrivateNetworkGuard.testAllowedHosts = previousHosts + "127.0.0.1"
    }

    @AfterTest
    fun cleanup() {
        PrivateNetworkGuard.testAllowedHosts = previousHosts
        StreamPing.clearCache()
    }

    private fun link(name: String, url: String, quality: Int = 1080): VideoLink =
        ExtractorLink(
            source = "Test",
            name = name,
            url = url,
            referer = "",
            quality = quality,
            type = ExtractorLinkType.VIDEO,
        ) to null

    @Test
    fun pickFirstUsableAndPickNextLinkSkipErroredLinksEvenWhenShouldUseLinkIsTrue() {
        val a = link("Source A", "https://a.example.com/a.mkv")
        val b = link("Source B", "https://b.example.com/b.mkv")
        val c = link("Source C", "https://c.example.com/c.mkv")

        // Mirrors default ProfileSettings.HideErrorSources = false (shouldUseLink stays true on errored links)
        val links = listOf(
            DisplayLink(a, shouldUseLink = true, priority = 10),
            DisplayLink(b, shouldUseLink = true, priority = 8),
            DisplayLink(c, shouldUseLink = true, priority = 6),
        )

        // Waiting for more sources: errored A must not be re-selected
        assertEquals(b, PlayerSession.pickFirstUsableLink(links, errored = setOf(a))?.link)
        assertNull(PlayerSession.pickFirstUsableLink(links, errored = setOf(a, b, c)))

        // User picked C (index 2), C failed -> wraps to A (index 0) -> A fails -> B (index 1) -> B fails -> must NOT re-pick errored C at index 2
        assertEquals(a, PlayerSession.pickNextLink(links, errored = setOf(c), selectedLink = c, fallbackLink = null)?.link)
        assertEquals(b, PlayerSession.pickNextLink(links, errored = setOf(c, a), selectedLink = a, fallbackLink = null)?.link)
        assertNull(PlayerSession.pickNextLink(links, errored = setOf(c, a, b), selectedLink = b, fallbackLink = null))

        // Fallback link is kept out of nextLink so other sources are tried first
        assertEquals(b, PlayerSession.pickNextLink(links, errored = setOf(c), selectedLink = c, fallbackLink = a)?.link)
        assertNull(PlayerSession.pickNextLink(links, errored = setOf(c, b), selectedLink = b, fallbackLink = a))
    }

    @Test
    fun refreshSourcePingsHandlesIncrementalAndForcedRefreshWithoutStaleState() {
        val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
        else Files.createTempDirectory("cs3d-session-ping").toFile().apply { deleteOnExit() }
        DesktopBootstrap.init(dir)

        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptThread = Thread {
                repeat(4) { runCatching { server.accept().close() } }
            }.apply { isDaemon = true; start() }

            val url = "http://127.0.0.1:${server.localPort}/video.mkv"
            val l1 = link("Server 1", url)
            val vm = PlayerGeneratorViewModel()
            lateinit var session: PlayerSession
            EventQueue.invokeAndWait {
                session = PlayerSession(
                    vm = vm,
                    generator = ExtractorLinkGenerator(emptyList(), emptyList()),
                    index = 0,
                    sync = SyncViewModel(),
                    exit = {},
                )
            }
            try {
                // Wait for the initial empty ExtractorLinkGenerator loadLinks() pass to settle so its Resource.Loading does not reset state mid-test
                val settleDeadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < settleDeadline) {
                    var settled = false
                    EventQueue.invokeAndWait { settled = !vm.isLoadingLinks && session.failure != null }
                    if (settled) break
                    Thread.sleep(20)
                }

                EventQueue.invokeAndWait {
                    session.holdAutoPlay()
                    assertEquals(-1L, session.autoPlayAt)
                    vm.modifyState { add(l1) }
                    // Rapid overlapping refresh calls: forced refresh cancels earlier pass without stale finally clearing pingingSources early
                    session.refreshSourcePings(forceRefresh = false)
                    session.refreshSourcePings(forceRefresh = true)
                }

                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    var done = false
                    EventQueue.invokeAndWait {
                        done = !session.pingingSources && session.sourcePings.containsKey("127.0.0.1:${server.localPort}")
                    }
                    if (done) break
                    Thread.sleep(25)
                }

                EventQueue.invokeAndWait {
                    assertFalse(session.pingingSources)
                    val res = session.sourcePings["127.0.0.1:${server.localPort}"]
                    assertIs<StreamPing.Result.Ok>(res)
                    assertTrue(res.ms >= 1)

                    // Reload clears stale pings and resets pingingSources
                    session.releaseForReload()
                    assertTrue(session.sourcePings.isEmpty())
                    assertFalse(session.pingingSources)
                }
            } finally {
                EventQueue.invokeAndWait { session.release() }
                acceptThread.join(1000)
            }
        }
    }
}
