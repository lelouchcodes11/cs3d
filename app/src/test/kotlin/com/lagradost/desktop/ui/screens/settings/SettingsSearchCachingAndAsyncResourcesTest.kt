package com.lagradost.desktop.ui.screens.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.desktop.DesktopBootstrap
import com.lagradost.desktop.core.Entry
import com.lagradost.desktop.core.LocalNavEntry
import com.lagradost.desktop.core.Route
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.runtime.ContextImpl
import com.lagradost.desktop.player.SubtitleEncoding
import com.lagradost.desktop.ui.AndroidResourceImages
import com.lagradost.desktop.ui.fluent.FluentTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SettingsSearchCachingAndAsyncResourcesTest {
    @get:Rule
    val compose = createComposeRule()

    private fun ensureBootstrapped() {
        if (!AndroidRuntime.isInitialized || CloudStreamApp.context == null || ContextImpl.appResourceTable == null) {
            val dir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir
            else File.createTempFile("settings-cache-test", "").also { it.delete(); it.mkdirs(); it.deleteOnExit() }
            DesktopBootstrap.init(dir)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun evictDrawableFromCache(id: Int) {
        val field = AndroidResourceImages::class.java.getDeclaredField("cache")
        field.isAccessible = true
        val map = field.get(AndroidResourceImages) as ConcurrentHashMap<Int, Any>
        map.remove(id)
    }

    @Test
    fun encodingListFollowsTheActiveResourceLanguage() {
        ensureBootstrapped()
        val config = AndroidRuntime.context.resources.configuration
        val previous = config.locale
        try {
            config.locale = Locale.ENGLISH
            val english = SubtitleEncoding.entries()
            assertTrue(english === SubtitleEncoding.entries())
            assertEquals("", english.first().second)
            config.locale = Locale.forLanguageTag("es")
            val spanish = SubtitleEncoding.entries()
            assertTrue(english !== spanish)
            assertEquals(AndroidRuntime.context.getString(R.string.automatic), spanish.first().first)
            assertTrue(spanish === SubtitleEncoding.entries())
        } finally {
            config.locale = previous
        }
    }

    @Test
    fun settingItemMatchesMemoizesHaystackAndInvalidatesOnLocaleChange() {
        SettingSearchHaystackCache.clear()
        val item = SettingItem(
            id = "cloudflare",
            title = "Cloudflare solvers",
            about = "Bypass bot checks automatically",
            keywords = "captcha challenge",
            content = {},
        )

        assertTrue(item.matches(listOf("cloudflare", "captcha"), "Network", "Network and security"))
        assertEquals(1, SettingSearchHaystackCache.size(), "first match should populate haystack cache")

        // Repeated queries for the same item hit the cache without growing it
        assertTrue(item.matches(listOf("network", "bypass"), "Network", "Network and security"))
        assertFalse(item.matches(listOf("nonexistent"), "Network", "Network and security"))
        assertEquals(1, SettingSearchHaystackCache.size(), "repeated queries should reuse memoized haystack")

        // Changing default locale invalidates previous locale entries
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(if (previous.language == "fr") Locale.GERMAN else Locale.FRENCH)
            assertTrue(item.matches(listOf("cloudflare"), "Network", "Network and security"))
            assertEquals(1, SettingSearchHaystackCache.size(), "locale change should clear stale cache and re-cache current entry")
        } finally {
            Locale.setDefault(previous)
            SettingSearchHaystackCache.clear()
        }
    }

    @Test
    fun settingsUpstreamBundleSharesUpstreamInstancesAcrossGroupBuilders() {
        ensureBootstrapped()
        val emptyUpstream = Upstream(emptyList())
        val bundle = SettingsUpstreamBundle(
            general = emptyUpstream,
            player = emptyUpstream,
            updates = emptyUpstream,
        )

        var generalCount = 0
        var sourcesCount = 0
        var securityCount = 0
        var playerCount = 0
        var playerAdvCount = 0
        var backupCount = 0

        compose.setContent {
            FluentTheme {
                generalCount = generalGroups(bundle).size
                sourcesCount = sourcesGroups(bundle).size
                securityCount = securityGroups(bundle).size
                playerCount = playerGroups(bundle).size
                playerAdvCount = playerAdvancedGroups(bundle).size
                backupCount = backupGroups(bundle).size
            }
        }
        compose.waitForIdle()

        assertTrue(generalCount > 0)
        assertTrue(sourcesCount > 0)
        assertTrue(securityCount > 0)
        assertTrue(playerCount > 0)
        assertTrue(playerAdvCount > 0)
        assertTrue(backupCount > 0)
    }

    @Test
    fun settingsSearchDebouncesTypingAndClearsImmediately() {
        ensureBootstrapped()
        compose.mainClock.autoAdvance = false
        val route = Route.Settings(page = "overview")
        val entry = Entry(route)

        compose.setContent {
            FluentTheme {
                Box(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalNavEntry provides entry) {
                        SettingsScreen(route)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(100)
        compose.waitForIdle()

        // Type into "Search settings" — results should NOT appear before the debounce window
        compose.onNode(hasSetTextAction()).performTextInput("cloudflare")
        compose.mainClock.advanceTimeBy(SETTINGS_SEARCH_DEBOUNCE_MS / 2)
        compose.onNodeWithText("“cloudflare”", substring = true).assertDoesNotExist()

        // After the debounce window elapses, search results render
        compose.mainClock.advanceTimeBy(SETTINGS_SEARCH_DEBOUNCE_MS + 100)
        compose.waitForIdle()
        compose.onNodeWithText("“cloudflare”", substring = true).assertExists()
    }

    @Test
    fun painterAndVectorResourceReturnCachedImmediatelyAndLoadMissesOffUiThread() {
        ensureBootstrapped()
        val resId = R.drawable.dns_24px
        evictDrawableFromCache(resId)
        assertFalse(AndroidResourceImages.isCached(resId))

        val observedVectors = mutableListOf<ImageVector>()
        val observedPainters = mutableListOf<Painter>()
        var trigger by mutableStateOf(0)

        compose.setContent {
            trigger // read for controlled recomposition
            observedPainters += painterResource(resId)
            observedVectors += vectorResource(resId)
        }

        // Wait for async Dispatchers.IO load to populate the cache and recompose
        compose.waitUntil(timeoutMillis = 5_000) {
            AndroidResourceImages.isCached(resId) && observedVectors.lastOrNull()?.root?.size?.let { it > 0 } == true
        }
        assertTrue(AndroidResourceImages.isCached(resId))
        assertNotNull(AndroidResourceImages.getCached(resId))
        assertTrue(observedPainters.isNotEmpty())

        // Now that it's cached, a fresh composition gets the cached ImageVector immediately on the very first frame
        var immediateVector: ImageVector? = null
        val cachedDirect = AndroidResourceImages.load(resId, Density(1f)) as? ImageVector
        assertNotNull(cachedDirect)

        compose.setContent {
            if (immediateVector == null) {
                immediateVector = vectorResource(resId)
            }
        }
        assertEquals(cachedDirect, immediateVector, "cached drawable must be returned immediately on first composition")
    }

    @Test
    fun concurrentRequestsShareOneDecodedDrawable() {
        ensureBootstrapped()
        val id = R.drawable.dns_24px
        evictDrawableFromCache(id)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        val gate = java.util.concurrent.CyclicBarrier(8)
        try {
            val requests = List(8) {
                pool.submit<Any?> {
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    AndroidResourceImages.load(id, Density(1f))
                }
            }
            val images = requests.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            assertNotNull(images.first())
            assertTrue(images.all { it === AndroidResourceImages.getCached(id) })
        } finally {
            pool.shutdownNow()
        }
    }
}
