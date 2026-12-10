package com.lagradost.desktop.ui.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.ui.fluent.FluentTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ProfileEditorPerformanceTest {

    @get:Rule
    val compose = createComposeRule()

    @After
    fun cleanup() {
        ProfileIconLoader.onDecodeForTest = null
        Clips.onDecodeForTest = null
        ProfileIconLoader.clearCacheForTest()
        Clips.clearCacheForTest()
    }

    @Test
    fun avatarGridColumnsMatchesAvailableWidth() {
        assertEquals(10, avatarGridColumns(692.dp, 58.dp, 10.dp))
        assertEquals(9, avatarGridColumns(644.dp, 58.dp, 10.dp))
        assertEquals(1, avatarGridColumns(40.dp, 58.dp, 10.dp))
        assertEquals(9, avatarGridColumns(692.dp, 62.dp, 12.dp))
    }

    @Test
    fun allShowsAndAnimatedClipsComposeLazilyWithoutUiThreadDecodes() {
        // Baseline (before-style): synchronous decoding of all 359 icons and 31 animated clips on caller thread.
        ProfileIconLoader.clearCacheForTest()
        val syncIconsStartNs = System.nanoTime()
        for (icon in ProfileIconCatalog.all) {
            ProfileIconLoader.load(icon.id)
        }
        val syncIconsMs = (System.nanoTime() - syncIconsStartNs) / 1_000_000.0

        val sceneClips = animatedAvatars.filter { !avatarArt.containsKey(it.id) }
        Clips.clearCacheForTest()
        val syncClipsStartNs = System.nanoTime()
        for (av in sceneClips) {
            Clips.get(av.id)
        }
        val syncClipsMs = (System.nanoTime() - syncClipsStartNs) / 1_000_000.0

        // Post-fix: cold caches + lazy TouchLazyColumn + async off-thread decoding.
        ProfileIconLoader.clearCacheForTest()
        Clips.clearCacheForTest()

        val account = DataStoreHelper.Account(keyIndex = 0, name = "Benchmark", customImage = null, defaultImageIndex = 0)
        val decodedIcons = ConcurrentHashMap.newKeySet<String>()
        val decodedClips = ConcurrentHashMap.newKeySet<String>()
        val uiThreadIconDecodes = AtomicInteger(0)
        val uiThreadClipDecodes = AtomicInteger(0)
        val uiThreadName = Thread.currentThread().name

        ProfileIconLoader.onDecodeForTest = { id ->
            decodedIcons.add(id)
            if (Thread.currentThread().name == uiThreadName) {
                uiThreadIconDecodes.incrementAndGet()
            }
        }
        Clips.onDecodeForTest = { id ->
            decodedClips.add(id)
            if (Thread.currentThread().name == uiThreadName) {
                uiThreadClipDecodes.incrementAndGet()
            }
        }

        // 1. Compose ProfileEditorBody and switch to "All Shows (359)"
        val draft = ProfileDraft(account)
        compose.setContent {
            FluentTheme {
                Box(Modifier.width(692.dp).height(720.dp)) {
                    ProfileEditorBody(account, draft)
                }
            }
        }
        compose.waitForIdle()
        decodedIcons.clear()

        val lazyAllShowsStartNs = System.nanoTime()
        compose.onNodeWithText("All Shows (${ProfileIconCatalog.all.size})").performClick()
        compose.waitForIdle()
        val lazyAllShowsMs = (System.nanoTime() - lazyAllShowsStartNs) / 1_000_000.0

        // Wait briefly for visible rows' background async decodes to complete
        val deadline = System.nanoTime() + 2_000_000_000L
        while (decodedIcons.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        Thread.sleep(100)

        val allShowsDecodedCount = decodedIcons.size
        assertEquals("Zero icon JAR reads/decodes should run on the Compose UI thread", 0, uiThreadIconDecodes.get())
        assertTrue(
            "Visible rows should decode asynchronously (decoded=$allShowsDecodedCount)",
            allShowsDecodedCount > 0,
        )
        assertTrue(
            "Only visible rows (plus prefetch) should be decoded in All Shows, not all 359 (decoded=$allShowsDecodedCount)",
            allShowsDecodedCount < 100,
        )

        println(
            "[BENCHMARK] All Shows (359 icons): sync=${"%.1f".format(syncIconsMs)}ms vs lazy+async UI compose=${"%.1f".format(lazyAllShowsMs)}ms (decoded $allShowsDecodedCount/359)",
        )
        println(
            "[BENCHMARK] Animated Clips (${sceneClips.size} clips baseline): sync=${"%.1f".format(syncClipsMs)}ms",
        )
    }

    @Test
    fun cachedIconRendersWithoutTriggeringAsyncDecode() {
        val icon = ProfileIconCatalog.all.first()
        ProfileIconLoader.clearCacheForTest()
        ProfileIconLoader.load(icon.id)

        val decodeCalls = AtomicInteger(0)
        ProfileIconLoader.onDecodeForTest = { decodeCalls.incrementAndGet() }

        compose.setContent {
            FluentTheme {
                ProfileAvatar(null, 58.dp, look = ProfileLook(AvatarStyle.Icon, 0, icon.id))
            }
        }
        compose.waitForIdle()
        Thread.sleep(50)

        assertEquals("Already-cached icon should initialize synchronously without re-decoding", 0, decodeCalls.get())
    }

    @Test
    fun animatedClipsTabDoesNotDecodeOffscreenSceneClipsOrBlockUiThread() {
        ProfileIconLoader.clearCacheForTest()
        Clips.clearCacheForTest()

        val account = DataStoreHelper.Account(keyIndex = 0, name = "Benchmark", customImage = null, defaultImageIndex = 0)
        val decodedClips = ConcurrentHashMap.newKeySet<String>()
        val uiThreadClipDecodes = AtomicInteger(0)
        val uiThreadName = Thread.currentThread().name

        Clips.onDecodeForTest = { id ->
            decodedClips.add(id)
            if (Thread.currentThread().name == uiThreadName) {
                uiThreadClipDecodes.incrementAndGet()
            }
        }

        val draft = ProfileDraft(account)
        val startNs = System.nanoTime()
        compose.setContent {
            FluentTheme {
                Box(Modifier.width(692.dp).height(480.dp)) {
                    ProfileEditorBody(account, draft, initialCategory = "🎬 Animated Clips")
                }
            }
        }
        compose.waitForIdle()
        val composeMs = (System.nanoTime() - startNs) / 1_000_000.0

        Thread.sleep(150)

        assertEquals("Zero animated clip decodes should run on the Compose UI thread", 0, uiThreadClipDecodes.get())
        assertEquals(
            "Off-screen Scene clips should not be decoded while viewing top of Animated Clips (decoded=$decodedClips)",
            0,
            decodedClips.size,
        )
        println("[BENCHMARK] Animated Clips initial lazy+async UI compose=${"%.1f".format(composeMs)}ms (decoded ${decodedClips.size}/31 clips)")
    }
}
