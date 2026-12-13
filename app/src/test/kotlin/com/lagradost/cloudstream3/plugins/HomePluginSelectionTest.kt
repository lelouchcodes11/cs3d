package com.lagradost.cloudstream3.plugins

import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

class HomePluginSelectionTest {
    private val bundle = PluginData("Bundle", null, false, "local/bundle.cs3", 1)
    private val named = PluginData("FilmProvider", "https://example.invalid", true, "online/film.cs3", 1)

    @Test fun rememberedBundleWinsEvenWhenAnotherPluginMatchesByName() {
        val match = findHomePlugin("Film", mapOf("Film" to bundle.filePath), arrayOf(named)) { arrayOf(bundle) }
        assertSame(bundle, match)
    }

    @Test fun removedOrUnrelatedHintCannotLoadAnArbitraryFile() {
        val stale = mapOf("Film" to "gone.cs3")
        assertNull(findHomePlugin("Film", stale, emptyArray()) { arrayOf(bundle) })
        assertSame(named, findHomePlugin("Film", stale, arrayOf(named)) { arrayOf(bundle) })
        val other = mapOf("Music" to bundle.filePath)
        assertSame(named, findHomePlugin("Film", other, arrayOf(named)) { error("unexpected local lookup") })
    }

    @Test fun onlineBundleAndFirstLaunchAvoidReadingLocalPlugins() {
        val hint = mapOf("Cinema" to named.filePath)
        assertSame(named, findHomePlugin("Cinema", hint, arrayOf(named)) { error("unexpected local lookup") })
        assertSame(named, findHomePlugin("Film", null, arrayOf(named)) { error("unexpected local lookup") })
    }

    @Test fun matchesRebasedExtensionPathsAndCaseInsensitiveNames() {
        val moved = PluginData("MultiMoviesProvider", "https://example.invalid/m.cs3", true, "D:/Portable/files/Extensions/repo/MultiMovies.cs3", 2)
        val oldHint = mapOf("multimovies" to "C:/OldDir/files/Extensions/repo/MultiMovies.cs3")
        assertSame(moved, findHomePlugin("MultiMovies", oldHint, arrayOf(moved)) { error("unexpected local lookup") })
        assertSame(moved, findHomePlugin("Multi Movies", null, arrayOf(moved)) { error("unexpected local lookup") })
    }
}
