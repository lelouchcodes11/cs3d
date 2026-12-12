/**
 * MIT License
 *
 * Copyright (c) 2026 Konstantin Tskhovrebov
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.lagradost.cloudstream3.utils

import kotlin.math.round

// Taken from https://github.com/terrakok/FuzzyKot/blob/f794d43/fuzzykot/src/commonMain/kotlin/com/github/terrakok/fuzzykot/Levenshtein.kt
object Levenshtein {
    fun ratio(s1: String, s2: String, processor: (String) -> String = { it }): Int {
        val p1 = processor(s1)
        val p2 = processor(s2)
        return round(100 * basicRatio(p1, p2)).toInt()
    }

    fun partialRatio(s1: String, s2: String, processor: (String) -> String = { it }): Int {
        val p1 = processor(s1)
        val p2 = processor(s2)

        val shorter: String
        val longer: String

        if (p1.length < p2.length) {
            shorter = p1
            longer = p2
        } else {
            shorter = p2
            longer = p1
        }

        if (shorter.isEmpty()) return if (longer.isEmpty()) 100 else 0

        // The final block always aligns the two ends, even if no characters matched.
        val endOffset = longer.length - shorter.length
        var best = basicRatio(shorter, longer, endOffset)
        if (best > .995) return 100

        var previous = endOffset
        forEachMatchOffset(shorter, longer) { offset ->
            val start = offset.coerceAtLeast(0)
            if (start != previous && start != endOffset) {
                previous = start
                val end = minOf(start + shorter.length, longer.length)
                val ratio = basicRatio(shorter, longer, start, end)
                if (ratio > .995) return 100
                if (ratio > best) best = ratio
            }
        }

        return round(100 * best).toInt()
    }

    // With substitution cost two, the unchanged characters are the longest
    // common subsequence. Score a window of b without copying its substring.
    private fun basicRatio(a: String, b: String, start: Int = 0, end: Int = b.length): Double {
        val total = a.length + (end - start)
        if (total == 0) return 1.0

        var prefix = 0
        while (prefix < a.length && start + prefix < end && a[prefix] == b[start + prefix]) prefix++
        var aEnd = a.length
        var bEnd = end
        while (aEnd > prefix && bEnd > start + prefix && a[aEnd - 1] == b[bEnd - 1]) {
            aEnd--
            bEnd--
        }
        val edges = prefix + (a.length - aEnd)
        val middle = if (aEnd - prefix < bEnd - start - prefix) {
            commonLength(b, start + prefix, bEnd, a, prefix, aEnd)
        } else {
            commonLength(a, prefix, aEnd, b, start + prefix, bEnd)
        }
        return 2.0 * (edges + middle) / total
    }

    private fun commonLength(a: String, from: Int, to: Int, b: String, start: Int, end: Int): Int {
        val size = end - start
        if (size == 0) return 0
        if (size == 1) {
            for (i in from until to) if (a[i] == b[start]) return 1
            return 0
        }
        val row = IntArray(size + 1)
        for (i in from until to) {
            val ch = a[i]
            var diagonal = 0
            for (j in 1..size) {
                val above = row[j]
                row[j] = if (ch == b[start + j - 1]) diagonal + 1 else maxOf(above, row[j - 1])
                diagonal = above
            }
        }
        return row[size]
    }
}

// Only the alignment of each matching run is needed for partialRatio. Visit
// these directly during traceback instead of building edits and matching blocks.
private inline fun forEachMatchOffset(a: String, b: String, visit: (Int) -> Unit) {
    var prefix = 0
    while (prefix < a.length && a[prefix] == b[prefix]) prefix++
    if (prefix > 0) visit(0)

    // The common suffix has the same offset as the final block, already scored.
    var rows = a.length - prefix
    var cols = b.length - prefix
    while (rows > 0 && a[prefix + rows - 1] == b[prefix + cols - 1]) {
        rows--
        cols--
    }
    if (rows == 0) return

    val stride = cols + 1
    val matrix = IntArray((rows + 1) * stride)
    for (j in 1..cols) matrix[j] = j
    for (i in 1..rows) {
        val row = i * stride
        matrix[row] = i
        val ch = a[prefix + i - 1]
        for (j in 1..cols) {
            val index = row + j
            val diagonal = matrix[index - stride - 1] + if (ch == b[prefix + j - 1]) 0 else 1
            matrix[index] = minOf(diagonal, matrix[index - 1] + 1, matrix[index - stride] + 1)
        }
    }

    // Preserve the original tie-breaks: continue an insertion/deletion first,
    // then prefer a diagonal step, then insertion before deletion.
    var i = rows
    var j = cols
    var direction = 0
    while (i > 0 && j > 0) {
        val index = i * stride + j
        val cost = matrix[index]
        val insert = cost == matrix[index - 1] + 1
        val delete = cost == matrix[index - stride] + 1
        val match = a[prefix + i - 1] == b[prefix + j - 1]
        when {
            direction < 0 && insert -> j--
            direction > 0 && delete -> i--
            cost == matrix[index - stride - 1] + (if (match) 0 else 1) -> {
                if (match) visit(j - i)
                i--
                j--
                direction = 0
            }
            insert -> {
                j--
                direction = -1
            }
            else -> {
                i--
                direction = 1
            }
        }
    }
}
