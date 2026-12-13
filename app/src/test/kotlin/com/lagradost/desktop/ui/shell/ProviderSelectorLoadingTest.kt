package com.lagradost.desktop.ui.shell

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.desktop.net.CachedProvider
import com.lagradost.desktop.net.PluginLoadSnapshot
import com.lagradost.desktop.net.PluginLoadState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProviderSelectorLoadingTest {
    @AfterTest
    fun tearDown() {
        PluginLoadState.resetForTest()
    }

    @Test
    fun showsLoadedAndStillLoadingExtensionsWithoutDuplicates() {
        val p1 = PluginLoadState.normalizePath("ext/cine.cs3")
        val p2 = PluginLoadState.normalizePath("ext/stream.cs3")
        val p3 = PluginLoadState.normalizePath("ext/firstRun.cs3")
        val snapshot = PluginLoadSnapshot(
            isLoading = true,
            loadedCount = 1,
            totalCount = 3,
            loadingPaths = setOf(p2, p3),
            revision = 2,
            cachedProviders = listOf(
                CachedProvider("CineStream", p1, "en", listOf("Movie", "TvSeries"), hasMainPage = true),
                CachedProvider("StreamPlay", p2, "en", listOf("Movie"), hasMainPage = true),
                CachedProvider("NoHomeOnly", p2, "en", listOf("Movie"), hasMainPage = false),
            ),
        )
        val loaded = listOf(
            SelectorProvider("CineStream", isLoading = false, pluginPath = p1, lang = "en", types = listOf(TvType.Movie)),
        )
        val installed = listOf(
            PluginData("CineStreamProvider", "https://example.invalid/c.cs3", true, p1, 1),
            PluginData("StreamPlayProvider", "https://example.invalid/s.cs3", true, p2, 1),
            PluginData("MultiMoviesProvider", "https://example.invalid/m.cs3", true, p3, 1),
        )

        val result = buildProviderSelectorEntries(loaded, snapshot, installed)
        assertEquals(listOf("CineStream", "MultiMovies", "StreamPlay"), result.map { it.name })
        assertFalse(result.first { it.name == "CineStream" }.isLoading)
        assertTrue(result.first { it.name == "StreamPlay" }.isLoading)
        assertEquals(listOf(TvType.Movie), result.first { it.name == "StreamPlay" }.types)
        assertTrue(result.first { it.name == "MultiMovies" }.isLoading)
    }

    @Test
    fun catalogSerializationRoundTripAndProgressUpdates() {
        val entries = listOf(
            CachedProvider("CineStream", PluginLoadState.normalizePath("ext/cine.cs3"), "en", listOf("Movie", "Anime"), true),
            CachedProvider("HelperOnly", PluginLoadState.normalizePath("ext/helper.cs3"), "en", emptyList(), false),
        )
        val parsed = PluginLoadState.parseCatalog(PluginLoadState.serializeCatalog(entries))
        assertEquals(entries, parsed)

        PluginLoadState.beginStartupLoad(setOf("ext/a.cs3", "ext/b.cs3"))
        assertTrue(PluginLoadState.state.value.isLoading)
        assertEquals(0, PluginLoadState.state.value.loadedCount)
        assertEquals(2, PluginLoadState.state.value.totalCount)

        PluginLoadState.onPluginFinished("ext/a.cs3")
        assertTrue(PluginLoadState.state.value.isLoading)
        assertEquals(1, PluginLoadState.state.value.loadedCount)

        PluginLoadState.finishOnlineLoad()
        assertFalse(PluginLoadState.state.value.isLoading)
        assertTrue(PluginLoadState.state.value.loadingPaths.isEmpty())
    }
}
