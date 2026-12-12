package com.lagradost.cloudstream3.utils

import kotlin.test.Test
import kotlin.test.assertEquals

class LevenshteinTest {
    @Test fun ratioCountsSubstitutionsAsDeleteAndInsert() {
        for ((a, b, expected) in listOf(
            Triple("", "", 100), Triple("abc", "", 0), Triple("xyz", "xyz", 100),
            Triple("abc", "axc", 67), Triple("b", "abc", 50), Triple("冬春", "夏春", 50),
            Triple("abcd", "bcad", 75), Triple("ab", "cdefg", 0),
        )) {
            assertEquals(expected, Levenshtein.ratio(a, b))
            assertEquals(expected, Levenshtein.ratio(b, a))
        }
    }

    @Test fun partialRatioPreservesAlignmentAndRounding() {
        // Scores from the original edit-block implementation, including ambiguous alignments.
        for ((a, b, expected) in listOf(
            Triple("", "", 100), Triple("", "xyz", 0), Triple("foo", "xfoo", 100),
            Triple("ab", "abb", 100), Triple("abc", "acb", 67), Triple("glass", "wild glade", 60),
            Triple("abra", "barracuda", 75), Triple("xabcxy", "aabcdefxy", 50),
            Triple("snow", "the slow train", 75), Triple("東京", "京都", 50),
        )) {
            assertEquals(expected, Levenshtein.partialRatio(a, b), "$a vs $b")
        }
    }

    @Test fun processorRunsOnceOnEachOriginalArgument() {
        val seen = mutableListOf<String>()
        val score = Levenshtein.partialRatio("Winter Sun", "SUN") {
            seen.add(it)
            it.lowercase()
        }
        assertEquals(listOf("Winter Sun", "SUN"), seen)
        assertEquals(100, score)
    }
}
