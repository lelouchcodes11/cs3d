package com.lagradost.desktop.ui.screens.search

import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.ui.search.ExpandableSearchList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SearchScreenSortingTest {

    private data class FakeSearchResponse(
        override val name: String,
        override val url: String,
        override val apiName: String = "TestProvider",
        override var type: TvType? = TvType.TvSeries,
        override var posterUrl: String? = null,
        override var posterHeaders: Map<String, String>? = null,
        override var id: Int? = null,
        override var quality: SearchQuality? = null,
        override var score: Score? = null,
    ) : SearchResponse

    private fun item(name: String, url: String, provider: String = "P") =
        FakeSearchResponse(name = name, url = url, apiName = provider)

    private fun listOfItems(vararg items: SearchResponse) =
        ExpandableSearchList(list = items.toList(), currentPage = 1, hasNext = false)

    @Test
    fun titleTierHandlesExactMultiWordAccentsAndBlankTitles() {
        val words = listOf("breaking", "bad")
        val typed = "breaking bad"

        assertEquals(0, titleTier("Breaking Bad", words, typed))
        assertEquals(0, titleTier("  Breaking: Bad! ", words, typed))
        assertEquals(1, titleTier("Breaking Bad (2008)", words, typed))
        assertEquals(1, titleTier("Bad News: Breaking Stories", words, typed))
        assertEquals(2, titleTier("Bad Boys", words, typed))
        assertEquals(2, titleTier("", words, typed))
        assertEquals(2, titleTier("   ", words, typed))
        assertEquals(2, titleTier(null, words, typed))

        // Accents are preserved during tokenization
        assertEquals(0, titleTier("Pokémon", listOf("pokémon"), "pokémon"))
        assertEquals(1, titleTier("Pokémon: The First Movie", listOf("pokémon"), "pokémon"))
        assertEquals(2, titleTier("Pokemon", listOf("pokémon"), "pokémon"))
        assertEquals(1, titleTier("Le Fabuleux Destin d'Amélie Poulain", listOf("amélie"), "amélie"))
    }

    @Test
    fun titleNormalizationPreservesUnicodeNumbersAndSupplementaryLetters() {
        val query = "cafe \u2173 \u00bd \uD801\uDC28 \u0661"
        val words = query.split(' ')
        assertEquals(0, titleTier("  Cafe-\u2163! \u00bd \uD801\uDC00 \u0661  ", words, query))
        assertEquals(1, titleTier("Extra $query", words, query))
        assertEquals(2, titleTier("Cafe \u2163 \u00bd \u0661", words, query))
    }

    @Test
    fun orderedResultsReuseTheSourceListAndRetainCorrectMergeTiers() {
        val page = listOfItems(item("Test", "a"), item("Test (2026)", "b"), item("Other", "c"))
        val second = listOfItems(item("Unrelated", "d"), item("Test", "e"))
        val cache = SearchRankCache("test")
        val ranked = rankSearchResults(linkedMapOf("A" to page, "B" to second), cache.query, null, null, emptyList(), cache)
        assertTrue(page.list === ranked.getValue("A").list)
        assertEquals(listOf("d", "e"), second.list.map { it.url })
        assertEquals(listOf("a", "e", "b", "d", "c"), buildMergedSearchResults(ranked, cache.query, cache).map { it.url })
    }

    @Test
    fun rankSearchResultsOrdersProvidersByBestTierAndFirstMatchIndexAndSortsItemsStably() {
        val input = linkedMapOf(
            "Unrelated" to listOfItems(
                item("Nanbaka", "u1", "Unrelated"),
                item("Other Drama", "u2", "Unrelated"),
            ),
            "LateExact" to listOfItems(
                item("Bad Boys", "l1", "LateExact"),
                item("Bad Girls", "l2", "LateExact"),
                item("Breaking Bad", "l3", "LateExact"),
                item("Breaking Bad Movie", "l4", "LateExact"),
            ),
            "EarlyExact" to listOfItems(
                item("Breaking Bad", "e1", "EarlyExact"),
                item("Unrelated Show", "e2", "EarlyExact"),
            ),
            "PartialMatch" to listOfItems(
                item("Breaking Bad: El Camino", "p1", "PartialMatch"),
                item("Other", "p2", "PartialMatch"),
            ),
            "EmptyProvider" to listOfItems(),
        )

        val ranked = rankSearchResults(
            current = input,
            query = "breaking bad",
            only = null,
            homeProvider = null,
            pinnedNames = emptyList(),
        )

        assertEquals(listOf("EarlyExact", "LateExact", "PartialMatch", "Unrelated"), ranked.keys.toList())
        assertEquals(
            listOf("Breaking Bad", "Breaking Bad Movie", "Bad Boys", "Bad Girls"),
            ranked["LateExact"]!!.list.map { it.name },
        )
    }

    @Test
    fun rankSearchResultsPreservesInsertionOrderOnTiesAndPunctuationOnlyQueries() {
        val tied = linkedMapOf(
            "ProviderB" to listOfItems(item("Interstellar", "b1", "ProviderB")),
            "ProviderA" to listOfItems(item("Interstellar", "a1", "ProviderA")),
        )
        val rankedTied = rankSearchResults(tied, "interstellar", null, null, emptyList())
        assertEquals(listOf("ProviderB", "ProviderA"), rankedTied.keys.toList())

        val punctuationInput = linkedMapOf(
            "Second" to listOfItems(item("Zeta", "s1", "Second"), item("Alpha", "s2", "Second")),
            "First" to listOfItems(item("Beta", "f1", "First")),
        )
        val rankedPunctuation = rankSearchResults(punctuationInput, "!!! ---", null, null, emptyList())
        assertEquals(listOf("Second", "First"), rankedPunctuation.keys.toList())
        assertEquals(listOf("Zeta", "Alpha"), rankedPunctuation["Second"]!!.list.map { it.name })
    }

    @Test
    fun homeProviderBoostAppliesOnlyWhenMatchingAndNotFilteredByOnly() {
        val input = linkedMapOf(
            "ExactProvider" to listOfItems(item("Breaking Bad", "e1", "ExactProvider")),
            "HomeMatching" to listOfItems(item("Breaking Bad Special", "h1", "HomeMatching")),
            "HomeUnrelated" to listOfItems(item("Nanbaka", "u1", "HomeUnrelated")),
        )

        // Matching home provider is boosted above ExactProvider
        val withMatchingHome = rankSearchResults(input, "breaking bad", null, "HomeMatching", emptyList())
        assertEquals(listOf("HomeMatching", "ExactProvider", "HomeUnrelated"), withMatchingHome.keys.toList())

        // Unrelated home provider (bestTier == 2) is NOT boosted
        val withUnrelatedHome = rankSearchResults(input, "breaking bad", null, "HomeUnrelated", emptyList())
        assertEquals(listOf("ExactProvider", "HomeMatching", "HomeUnrelated"), withUnrelatedHome.keys.toList())

        // Single-provider search (only != null) does NOT boost homeProvider
        val withOnlyFilter = rankSearchResults(input, "breaking bad", "ExactProvider", "HomeMatching", emptyList())
        assertEquals(listOf("ExactProvider", "HomeMatching", "HomeUnrelated"), withOnlyFilter.keys.toList())

        // Punctuation-only query still boosts home provider when only == null
        val punctuationBoost = rankSearchResults(input, "???", null, "HomeUnrelated", emptyList())
        assertEquals(listOf("HomeUnrelated", "ExactProvider", "HomeMatching"), punctuationBoost.keys.toList())
    }

    @Test
    fun pinnedPriorityTakesPrecedenceOverHomeBoostAndTierOrder() {
        val input = linkedMapOf(
            "ExactUnpinned" to listOfItems(item("Breaking Bad", "e1", "ExactUnpinned")),
            "HomeProvider" to listOfItems(item("Breaking Bad: Extra", "h1", "HomeProvider")),
            "PinnedSecond" to listOfItems(item("Unrelated Two", "p2", "PinnedSecond")),
            "PinnedFirst" to listOfItems(item("Unrelated One", "p1", "PinnedFirst")),
        )

        val ranked = rankSearchResults(
            current = input,
            query = "breaking bad",
            only = null,
            homeProvider = "HomeProvider",
            pinnedNames = listOf("PinnedFirst", "PinnedSecond"),
        )

        assertEquals(
            listOf("PinnedFirst", "PinnedSecond", "HomeProvider", "ExactUnpinned"),
            ranked.keys.toList(),
        )
    }

    @Test
    fun buildMergedSearchResultsInterleavesDeduplicatesAndBucketsByTier() {
        val ranked = linkedMapOf(
            "P1" to listOfItems(
                item("Breaking Bad", "url-shared", "P1"),
                item("Breaking Bad: Season 1", "url-p1-2", "P1"),
                item("Other Show 1", "url-p1-3", "P1"),
            ),
            "P2" to listOfItems(
                item("Breaking Bad", "url-shared", "P2"), // duplicate URL, should be dropped
                item("Breaking Bad", "url-p2-2", "P2"),
                item("Bad Drama", "url-p2-3", "P2"),
            ),
            "P3" to listOfItems(
                item("All About Breaking Bad", "url-p3-1", "P3"),
            ),
        )

        val merged = buildMergedSearchResults(ranked, "breaking bad")
        // Interleaved deduplicated order before tier bucketing:
        // [url-shared (0), url-p3-1 (1), url-p1-2 (1), url-p2-2 (0), url-p1-3 (2), url-p2-3 (2)]
        assertEquals(
            listOf("url-shared", "url-p2-2", "url-p3-1", "url-p1-2", "url-p1-3", "url-p2-3"),
            merged.map { it.url },
        )

        // Punctuation-only query preserves interleaved order
        val mergedPunctuation = buildMergedSearchResults(ranked, "!!!")
        assertEquals(
            listOf("url-shared", "url-p3-1", "url-p1-2", "url-p2-2", "url-p1-3", "url-p2-3"),
            mergedPunctuation.map { it.url },
        )
    }

    @Test
    fun rankSearchResultsEvaluatesEachItemTierExactlyOnce() {
        val providers = 20
        val itemsPerProvider = 50
        val input = buildDeterministicDataset(providers, itemsPerProvider)

        var rankEvaluations = 0
        val ranked = rankSearchResults(
            current = input,
            query = "breaking bad",
            only = null,
            homeProvider = "Provider-15",
            pinnedNames = listOf("Provider-18", "Provider-03"),
            tierEvaluator = { name, words, typed ->
                rankEvaluations++
                titleTier(name, words, typed)
            },
        )
        assertEquals(providers * itemsPerProvider, rankEvaluations)

        var mergedEvaluations = 0
        val merged = buildMergedSearchResults(
            results = ranked,
            query = "breaking bad",
            tierEvaluator = { name, words, typed ->
                mergedEvaluations++
                titleTier(name, words, typed)
            },
        )
        assertEquals(merged.size, mergedEvaluations)
    }

    @Test
    fun incrementalRankingAndMergingOnlyScoreNewProviderLists() {
        val query = "breaking bad"
        val ranks = SearchRankCache(query)
        val providers = buildDeterministicDataset(20, 50)
        val current = linkedMapOf<String, ExpandableSearchList>()
        var calls = 0
        val score = { name: String?, words: List<String>, typed: String ->
            calls++
            titleTier(name, words, typed)
        }
        fun verify(home: String?, pins: List<String>) {
            val snapshot = current.mapValues { it.value.copy() }
            val actual = rankSearchResults(snapshot, query, null, home, pins, ranks, score)
            val expected = rankSearchResults(snapshot, query, null, home, pins)
            assertEquals(expected.keys.toList(), actual.keys.toList())
            assertEquals(expected, actual)
            assertEquals(buildMergedSearchResults(expected, query), buildMergedSearchResults(actual, query, ranks, score))
        }
        for ((key, page) in providers) {
            current[key] = page
            verify("Provider-15", listOf("Provider-03"))
        }
        verify(null, listOf("Provider-04", "Provider-01"))
        assertEquals(1_000, calls)
        val key = current.keys.first()
        current[key] = ExpandableSearchList(current.getValue(key).list + item("Breaking Bad", "extra"), 2, false)
        verify(key, emptyList())
        assertEquals(1_051, calls)
        current.clear()
        verify(null, emptyList())
        assertTrue(ranks.rows.isEmpty())
    }

    @Test
    fun mergedGridKeepsFirstProviderForDuplicateUrlsAcrossMixedLengths() {
        val pages = linkedMapOf(
            "One" to listOfItems(item("Other", "same", "One")),
            "Two" to listOfItems(item("Breaking Bad", "same", "Two"), item("Breaking Bad live", "next")),
            "Three" to listOfItems(item("Breaking Bad", "exact"), item("Other", "last"), item("Bad Breaking", "tail")),
        )
        val cache = SearchRankCache("breaking bad")
        val ranked = rankSearchResults(pages, cache.query, null, null, listOf("One"), cache)
        val merged = buildMergedSearchResults(ranked, cache.query, cache)
        assertEquals(listOf("exact", "next", "tail", "same", "last"), merged.map { it.url })
        assertEquals("One", merged.single { it.url == "same" }.apiName)
        assertEquals(buildMergedSearchResults(ranked, "other"), buildMergedSearchResults(ranked, "other", cache))
    }

    @Test
    fun benchmarkBeforeAndAfterAcrossStreamingUpdates() {
        val providerCount = 20
        val itemsPerProvider = 50
        val fullDataset = buildDeterministicDataset(providerCount, itemsPerProvider)
        val providerKeys = fullDataset.keys.toList()
        val query = "breaking bad"
        val homeProvider = "Provider-15"
        val pinnedNames = listOf("Provider-18", "Provider-03")

        // Verify exact equivalence on the full dataset first
        val legacyFullRanked = legacyRankSearchResults(fullDataset, query, null, homeProvider, pinnedNames)
        val optimizedFullRanked = rankSearchResults(fullDataset, query, null, homeProvider, pinnedNames)
        assertEquals(legacyFullRanked.keys.toList(), optimizedFullRanked.keys.toList())
        for (key in legacyFullRanked.keys) {
            assertEquals(
                legacyFullRanked[key]!!.list.map { it.url },
                optimizedFullRanked[key]!!.list.map { it.url },
                "Item order mismatch for provider $key",
            )
        }
        val legacyFullMerged = legacyBuildMergedSearchResults(legacyFullRanked, query)
        val optimizedFullMerged = buildMergedSearchResults(optimizedFullRanked, query)
        assertEquals(legacyFullMerged.map { it.url }, optimizedFullMerged.map { it.url })

        // Warm up JIT
        repeat(3) {
            legacyRankSearchResults(fullDataset, query, null, homeProvider, pinnedNames)
            rankSearchResults(fullDataset, query, null, homeProvider, pinnedNames)
            legacyBuildMergedSearchResults(legacyFullRanked, query)
            buildMergedSearchResults(optimizedFullRanked, query)
        }

        // Simulate 20 streaming updates (providers arriving one by one, 1..20)
        val streamingSnapshots = (1..providerCount).map { count ->
            LinkedHashMap<String, ExpandableSearchList>(count).apply {
                for (i in 0 until count) {
                    val key = providerKeys[i]
                    put(key, fullDataset[key]!!)
                }
            }
        }

        val legacyStart = System.nanoTime()
        var legacySink = 0
        for (snapshot in streamingSnapshots) {
            val ranked = legacyRankSearchResults(snapshot, query, null, homeProvider, pinnedNames)
            val merged = legacyBuildMergedSearchResults(ranked, query)
            legacySink += merged.size
        }
        val legacyMs = (System.nanoTime() - legacyStart) / 1_000_000.0

        val optimizedStart = System.nanoTime()
        var optimizedSink = 0
        for (snapshot in streamingSnapshots) {
            val ranked = rankSearchResults(snapshot, query, null, homeProvider, pinnedNames)
            val merged = buildMergedSearchResults(ranked, query)
            optimizedSink += merged.size
        }
        val optimizedMs = (System.nanoTime() - optimizedStart) / 1_000_000.0

        assertEquals(legacySink, optimizedSink)
        println(
            "SearchScreenSortingTest benchmark (20 providers x 50 items x 20 streaming updates): " +
                "legacy=${"%.2f".format(legacyMs)}ms, optimized=${"%.2f".format(optimizedMs)}ms, " +
                "speedup=${"%.2f".format(legacyMs / optimizedMs.coerceAtLeast(0.001))}x"
        )
        assertTrue(
            optimizedMs < legacyMs,
            "Expected optimized sorting (${optimizedMs}ms) to be faster than legacy (${legacyMs}ms)",
        )
    }

    private fun buildDeterministicDataset(
        providerCount: Int,
        itemsPerProvider: Int,
    ): LinkedHashMap<String, ExpandableSearchList> {
        val map = LinkedHashMap<String, ExpandableSearchList>(providerCount)
        for (p in 0 until providerCount) {
            val providerName = "Provider-${p.toString().padStart(2, '0')}"
            val items = (0 until itemsPerProvider).map { i ->
                val title = when {
                    (p + i) % 19 == 0 -> "Breaking Bad"
                    (p + i) % 7 == 0 -> "Breaking Bad: Episode $i ($providerName)"
                    (p + i) % 5 == 0 -> "Bad Romance $i"
                    else -> "Unrelated Drama Title #$p-$i"
                }
                item(title, "https://example.com/$providerName/$i", providerName)
            }
            map[providerName] = ExpandableSearchList(items, currentPage = 1, hasNext = false)
        }
        return map
    }

    /** Faithful reproduction of the pre-optimization SearchScreen sorting logic for equivalence & benchmark checks */
    private fun legacySearchWords(text: String): List<String> =
        text.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }

    private fun legacyMatches(title: String?, words: List<String>): Boolean {
        if (title.isNullOrBlank()) return false
        val t = legacySearchWords(title).joinToString(" ")
        return words.all { it in t }
    }

    private fun legacyRankSearchResults(
        current: Map<String, ExpandableSearchList>,
        query: String,
        only: String?,
        homeProvider: String?,
        pinnedNames: List<String>,
    ): Map<String, ExpandableSearchList> {
        return current.filterValues { it.list.isNotEmpty() }.let { all ->
            val words = legacySearchWords(query)
            val typed = words.joinToString(" ")
            fun tier(name: String?) = when {
                legacySearchWords(name.orEmpty()).joinToString(" ") == typed -> 0
                legacyMatches(name, words) -> 1
                else -> 2
            }
            if (words.isEmpty()) all else all.entries
                .sortedWith(
                    compareBy(
                        { e -> e.value.list.minOfOrNull { r -> tier(r.name) } ?: 2 },
                        { e -> e.value.list.indexOfFirst { r -> tier(r.name) < 2 }.let { if (it < 0) Int.MAX_VALUE else it } },
                    )
                )
                .associate { e -> e.key to e.value.copy(list = e.value.list.sortedBy { r -> tier(r.name) }) }
        }.let { all ->
            val words = legacySearchWords(query)
            val first = homeProvider
                ?.takeIf { only == null && it in all && (words.isEmpty() || all[it]!!.list.any { r -> legacyMatches(r.name, words) }) }
            if (first == null) all else all.entries.sortedBy { if (it.key == first) 0 else 1 }.associate { it.key to it.value }
        }.let { shown ->
            if (pinnedNames.isEmpty()) shown
            else shown.entries.sortedBy { pinnedNames.indexOf(it.key).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } }
                .associate { it.key to it.value }
        }
    }

    private fun legacyBuildMergedSearchResults(
        results: Map<String, ExpandableSearchList>,
        query: String,
    ): List<SearchResponse> {
        val lists = results.values.map { it.list }
        val out = ArrayList<SearchResponse>()
        var index = 0
        while (true) {
            var added = 0
            for (sub in lists) if (sub.size > index) {
                out.add(sub[index])
                added++
            }
            if (added == 0) break
            index++
        }
        val words = legacySearchWords(query)
        val typed = words.joinToString(" ")
        return out.distinctBy { it.url }.sortedBy { r ->
            when {
                words.isEmpty() -> 0
                legacySearchWords(r.name).joinToString(" ") == typed -> 0
                legacyMatches(r.name, words) -> 1
                else -> 2
            }
        }
    }
}
