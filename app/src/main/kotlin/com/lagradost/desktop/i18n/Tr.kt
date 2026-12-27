package com.lagradost.desktop.i18n

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The words of the desktop screens in the language of the app (Settings > General > App language).
 *
 * The text of the Fluent screens is written in English in the code. [t] looks the English text up in the catalog of the language
 * (`i18n/<language>.tsv` next to the other resources: English text, a tab, the translation) and gives the English text back when there is no
 * translation. The place all of that text passes through is `FText`, so a screen needs no change to be translated: add its lines to the catalogs.
 *
 * Text with numbers or names in it is a template: `"Search {0} sources"` matches "Search 12 sources", and the translation puts the pieces
 * where its grammar wants them (`{1} {0}`), with plural forms where the number matters (`{0,plural,one{# başlık}other{# başlık}}`,
 * Arabic has six: zero, one, two, few, many, other). The pieces that were cut out are looked up on their own, so "3 · Series" is made of two
 * translated pieces. A line made of several parts joined by " · ", " • " or " - " is translated part by part.
 *
 * The strings that were shown without a translation are kept ([misses]) for the dev server's `/i18n` page.
 */
object Tr {
    private var version by mutableIntStateOf(0)

    @Volatile private var loadedFor: String? = null
    @Volatile private var catalog: Catalog? = null
    @Volatile private var language: String = "en"

    private val rtlLanguages = setOf("ar", "arz", "apc", "ars", "fa", "he", "iw", "ur", "ckb", "ps", "sd", "yi", "dv", "ug")

    /** the language files that serve a dialect */
    private val families = mapOf("arz" to "ar", "apc" to "ar", "ars" to "ar", "acm" to "ar")

    /** strings that were shown as they are in a language that has a catalog (dev tool) */
    private val missed = ConcurrentHashMap.newKeySet<String>()
    val misses: List<String> get() = missed.sorted()

    private fun ensureLoaded() {
        val want = Locale.getDefault().language.ifBlank { "en" }
        if (loadedFor == want) return
        synchronized(this) {
            if (loadedFor == want) return
            language = want
            catalog = if (want == "en") null else Catalog.load(families[want] ?: want)
            missed.clear()
            loadedFor = want
        }
    }

    /** Pre-touches Compose snapshot state on EDT without forcing synchronous strings.tsv parsing. */
    internal fun preTouchState() {
        version
    }

    /** The app language changed ([java.util.Locale.setDefault] was called): everything that shows text is drawn again */
    fun localeChanged() {
        val want = Locale.getDefault().language.ifBlank { "en" }
        if (loadedFor == want) return
        loadedFor = null
        ensureLoaded()
        version++
    }

    /** The English [text] of a screen in the language of the app */
    fun t(text: String): String {
        version // a composable that calls this is drawn again when the language changes
        if (text.length < 2) return text
        ensureLoaded()
        val c = catalog ?: return text
        val out = c.translate(text)
        if (out == text && missed.size < 4000 && text.any { it.isLetter() } && text.length <= 240) missed += text
        return out
    }

    /** [t] with the pieces filled in, for text that is made in the code: `Tr.f("Search {0} sources", n)` */
    fun f(template: String, vararg args: Any?): String {
        version
        ensureLoaded()
        val c = catalog
        val parts = c?.templateValues?.get(template)
        val strings = args.map { it.toString() }
        if (c != null && parts != null) return Catalog.render(parts, strings, c.language)
        var s = template
        strings.forEachIndexed { i, a -> s = s.replace("{$i}", a) }
        return t(s)
    }

    /** True for a language that is written from right to left: the screens are laid out the other way round */
    val rtl: Boolean
        get() {
            version
            ensureLoaded()
            return language in rtlLanguages
        }

    /** The language code of the app ("en", "tr", "ar" ...) */
    val code: String get() { ensureLoaded(); return language }

    /** Capital letters of the language: a Turkish "i" becomes "İ" */
    fun upper(text: String): String = text.uppercase(Locale.getDefault())

    fun lower(text: String): String = text.lowercase(Locale.getDefault())

    // -------------------------------------------------------------------------------------------------

    internal sealed interface Part
    internal class Lit(val text: String) : Part
    internal class Arg(val index: Int) : Part
    internal class Plural(val index: Int, val forms: Map<String, List<Part>>) : Part

    /** [labels]: the number of each placeholder of the English text, in the order they stand in it */
    internal class Template(
        val regex: Regex,
        val labels: IntArray,
        val literalLength: Int,
        val value: List<Part>,
        val prefix: String = "",
        val suffix: String = "",
        val middleLiterals: Array<String> = emptyArray(),
        val anchor: String = "",
        val minLength: Int = literalLength + labels.size,
        val rank: Int = 0,
    ) {
        val maxLabel: Int = labels.maxOrNull() ?: -1

        /** Fast literal and length pre-check before running [regex]. Never returns false when [regex] can match. */
        fun mightMatch(text: String): Boolean {
            if (text.length < minLength) return false
            if (prefix.isNotEmpty() && !text.startsWith(prefix)) return false
            if (suffix.isNotEmpty() && !text.endsWith(suffix)) return false
            if (middleLiterals.isNotEmpty()) {
                var pos = prefix.length + 1
                val endLimit = text.length - suffix.length - 1
                for (lit in middleLiterals) {
                    val idx = text.indexOf(lit, pos)
                    if (idx < 0 || idx + lit.length > endLimit) return false
                    pos = idx + lit.length + 1
                }
            }
            return true
        }
    }

    /** The English texts of one language and their translations */
    internal class Catalog(val language: String, val exact: Map<String, String>, val templates: List<Template>, val templateValues: Map<String, List<Part>>) {
        private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > MAX_CACHE_SIZE
        }

        private val prefixAscii = arrayOfNulls<Array<Template>>(128)
        private val prefixOther: Map<Char, Array<Template>>
        private val suffixAscii = arrayOfNulls<Array<Template>>(128)
        private val suffixOther: Map<Char, Array<Template>>
        private val unanchored: Array<Template>

        init {
            val byPrefix = HashMap<Char, MutableList<Template>>()
            val bySuffix = HashMap<Char, MutableList<Template>>()
            val other = ArrayList<Template>()
            for (t in templates) {
                when {
                    t.prefix.isNotEmpty() -> byPrefix.getOrPut(t.prefix[0]) { ArrayList() }.add(t)
                    t.suffix.isNotEmpty() -> bySuffix.getOrPut(t.suffix[t.suffix.length - 1]) { ArrayList() }.add(t)
                    else -> other.add(t)
                }
            }
            val pOther = HashMap<Char, Array<Template>>()
            for ((ch, list) in byPrefix) {
                val arr = list.toTypedArray()
                if (ch.code < 128) prefixAscii[ch.code] = arr else pOther[ch] = arr
            }
            val sOther = HashMap<Char, Array<Template>>()
            for ((ch, list) in bySuffix) {
                val arr = list.toTypedArray()
                if (ch.code < 128) suffixAscii[ch.code] = arr else sOther[ch] = arr
            }
            prefixOther = pOther
            suffixOther = sOther
            unanchored = other.toTypedArray()
        }

        private fun cacheGet(key: String): String? = synchronized(cache) { cache[key] }

        private fun cachePut(key: String, value: String) {
            synchronized(cache) { cache[key] = value }
        }

        internal fun cacheSize(): Int = synchronized(cache) { cache.size }

        internal fun isCached(key: String): Boolean = exact.containsKey(key) || synchronized(cache) { cache.containsKey(key) }

        fun translate(text: String): String {
            // Exact static dictionary hits are immutable after load: avoid synchronized LRU lock on ~90% of UI labels
            exact[text]?.let { return it }
            cacheGet(text)?.let { return it }
            val out = lookup(text, 0, 0)
            cachePut(text, out)
            return out
        }

        private fun prefixBucket(ch: Char): Array<Template>? =
            if (ch.code < 128) prefixAscii[ch.code] else prefixOther[ch]

        private fun suffixBucket(ch: Char): Array<Template>? =
            if (ch.code < 128) suffixAscii[ch.code] else suffixOther[ch]

        private fun lookup(text: String, depth: Int, sepMask: Int): String {
            exact[text]?.let { return it }
            if (depth > 0) cacheGet(text)?.let { return it }
            val trimmed = text.trim()
            if (trimmed != text && trimmed.isNotEmpty()) {
                val inner = lookup(trimmed, depth, sepMask)
                if (inner != trimmed) return text.substringBefore(trimmed) + inner + text.substringAfterLast(trimmed)
            }
            // "Loading…" and "Loading..." are the same line
            if (text.endsWith("...")) exact[text.dropLast(3) + "…"]?.let { return it }
            if (text.isNotEmpty()) {
                var bestTemplate: Template? = null
                var bestMatch: MatchResult? = null
                var bestRank = Int.MAX_VALUE

                val pBucket = prefixBucket(text[0])
                if (pBucket != null) {
                    for (t in pBucket) {
                        if (t.rank >= bestRank) break
                        if (!t.mightMatch(text)) continue
                        val m = t.regex.matchEntire(text) ?: continue
                        bestTemplate = t
                        bestMatch = m
                        bestRank = t.rank
                        break
                    }
                }
                val sBucket = suffixBucket(text[text.length - 1])
                if (sBucket != null) {
                    for (t in sBucket) {
                        if (t.rank >= bestRank) break
                        if (!t.mightMatch(text)) continue
                        val m = t.regex.matchEntire(text) ?: continue
                        bestTemplate = t
                        bestMatch = m
                        bestRank = t.rank
                        break
                    }
                }
                for (t in unanchored) {
                    if (t.rank >= bestRank) break
                    if (!t.mightMatch(text)) continue
                    val m = t.regex.matchEntire(text) ?: continue
                    bestTemplate = t
                    bestMatch = m
                    bestRank = t.rank
                    break
                }

                if (bestTemplate != null && bestMatch != null) {
                    val args = Array(bestTemplate.maxLabel + 1) { "" }
                    bestTemplate.labels.forEachIndexed { i, label ->
                        val piece = bestMatch.groupValues[i + 1]
                        args[label] = if (depth < 2) lookup(piece, depth + 1, 0) else piece
                    }
                    return render(bestTemplate.value, args.toList(), language)
                }
            }
            // several parts of one line
            if (depth < 2) {
                var triedMask = sepMask
                for (i in SEPARATORS.indices) {
                    val bit = 1 shl i
                    if ((triedMask and bit) != 0) continue
                    val sep = SEPARATORS[i]
                    if (!text.contains(sep)) continue
                    triedMask = triedMask or bit
                    val parts = text.split(sep)
                    var changed = false
                    val done = ArrayList<String>(parts.size)
                    for (part in parts) {
                        val translated = if (part.isBlank()) part else lookup(part, depth + 1, triedMask)
                        if (translated != part) changed = true
                        done.add(translated)
                    }
                    if (changed) return done.joinToString(sep)
                }
            }
            return text
        }

        companion object {
            internal const val MAX_CACHE_SIZE = 8192

            /** the places where a line that is made of several texts is cut (one per line, parts of a meta line, "label: description") */
            private val SEPARATORS = listOf("\n", " · ", " • ", " - ", ": ")
            private val PLACEHOLDER = Regex("""\{(\d+)}""")
            private val PLURAL_HEAD = Regex("""\{(\d+),plural,""")
            private val WORD_START = Regex("""\p{L}{2,}""")

            /** The catalog of [language] from `i18n/strings.tsv` (null: that language has no column) */
            fun load(language: String): Catalog? {
                val stream = Tr::class.java.classLoader.getResourceAsStream("i18n/strings.tsv") ?: return null
                val catalog = stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    parseLines(language, reader.lineSequence())
                }
                return catalog.takeIf { it.exact.isNotEmpty() || it.templates.isNotEmpty() }
            }

            /**
             * The table of all languages: the first line is `en`, a tab and the language codes ("en	ar	tr"), every other line the English text and its
             * translation in each language (a tab between, an empty cell = not translated yet); `#` starts a comment; `\n`, `\t` and `\\` are escapes
             */
            fun parse(language: String, text: String): Catalog = parseLines(language, text.lineSequence())

            private fun parseLines(language: String, lines: Sequence<String>): Catalog {
                val exact = HashMap<String, String>(2048)
                val rawTemplates = ArrayList<Template>(128)
                val values = HashMap<String, List<Part>>(128)
                var column = -1
                for (raw in lines) {
                    val line = raw.trimEnd('\r')
                    if (line.isBlank() || line.startsWith("#")) continue
                    if (column < 0) {
                        // the header
                        val cells = line.split('\t')
                        column = cells.indexOf(language)
                        if (column < 0) return Catalog(language, exact, rawTemplates, values)
                        continue
                    }
                    // Extract only column 0 and `column` without splitting all ~20 language columns into a List.
                    val firstTab = line.indexOf('\t')
                    if (firstTab <= 0) continue
                    val rawKey = line.substring(0, firstTab)
                    var rawVal = ""
                    if (column == 0) {
                        rawVal = rawKey
                    } else {
                        var col = 1
                        var pos = firstTab + 1
                        while (col < column) {
                            val nextTab = line.indexOf('\t', pos)
                            if (nextTab < 0) { pos = -1; break }
                            pos = nextTab + 1
                            col++
                        }
                        if (pos >= 0) {
                            val endTab = line.indexOf('\t', pos)
                            rawVal = if (endTab < 0) line.substring(pos) else line.substring(pos, endTab)
                        }
                    }
                    if (rawKey.isEmpty() || rawVal.isEmpty()) continue
                    val key = unescape(rawKey)
                    val value = unescape(rawVal)
                    if (key.isEmpty() || value.isEmpty()) continue
                    val found = if (key.indexOf('{') >= 0) PLACEHOLDER.findAll(key).toList() else emptyList()
                    if (found.isEmpty()) { exact[key] = value; continue }
                    // a key with hardly any words of its own ("E{0}", "{0} ep") is for numbers: it must not take any text that happens to start with an E
                    val letters = PLACEHOLDER.replace(key, "").count { it.isLetter() }
                    val startsWithAWord = WORD_START.containsMatchIn(key.substring(0, found.first().range.first))
                    val capture = if (letters < 4 && !startsWithAWord) """([0-9][0-9 .,/+\-]*?)""" else "(.+?)"
                    val pattern = StringBuilder("^")
                    var from = 0
                    var literal = 0
                    var prefix = ""
                    var anchor = ""
                    val middles = ArrayList<String>()
                    found.forEachIndexed { idx, m ->
                        val lit = key.substring(from, m.range.first)
                        if (idx == 0) {
                            prefix = lit
                        } else if (lit.isNotEmpty()) {
                            middles.add(lit)
                        }
                        if (lit.length > anchor.length) anchor = lit
                        if (lit.isNotEmpty()) pattern.append(Regex.escape(lit))
                        literal += lit.length
                        pattern.append(capture)
                        from = m.range.last + 1
                    }
                    val tail = key.substring(from)
                    if (tail.length > anchor.length) anchor = tail
                    if (tail.isNotEmpty()) pattern.append(Regex.escape(tail))
                    literal += tail.length
                    pattern.append('$')
                    val parsed = parseParts(value, IntArray(1), -1)
                    rawTemplates += Template(
                        regex = Regex(pattern.toString(), RegexOption.DOT_MATCHES_ALL),
                        labels = IntArray(found.size) { found[it].groupValues[1].toInt() },
                        literalLength = literal,
                        value = parsed,
                        prefix = prefix,
                        suffix = tail,
                        middleLiterals = middles.toTypedArray(),
                        anchor = anchor,
                        minLength = literal + found.size,
                    )
                    values[key] = parsed
                }
                rawTemplates.sortByDescending { it.literalLength }
                val templates = rawTemplates.mapIndexed { idx, t ->
                    Template(
                        regex = t.regex,
                        labels = t.labels,
                        literalLength = t.literalLength,
                        value = t.value,
                        prefix = t.prefix,
                        suffix = t.suffix,
                        middleLiterals = t.middleLiterals,
                        anchor = t.anchor,
                        minLength = t.minLength,
                        rank = idx,
                    )
                }
                return Catalog(language, exact, templates, values)
            }

            fun unescape(s: String): String {
                if (!s.contains('\\')) return s
                val sb = StringBuilder()
                var i = 0
                while (i < s.length) {
                    val c = s[i]
                    if (c == '\\' && i + 1 < s.length) {
                        when (s[i + 1]) {
                            'n' -> sb.append('\n')
                            't' -> sb.append('\t')
                            '\\' -> sb.append('\\')
                            else -> sb.append(s[i + 1])
                        }
                        i += 2
                    } else { sb.append(c); i++ }
                }
                return sb.toString()
            }

            /** `text {0} text {1,plural,one{# a}other{# b}}`: [at] is where the reading is; inside a plural form `#` is its number */
            private fun parseParts(s: String, at: IntArray, pluralArg: Int): List<Part> {
                val out = ArrayList<Part>()
                val lit = StringBuilder()
                fun flush() { if (lit.isNotEmpty()) { out += Lit(lit.toString()); lit.setLength(0) } }
                while (at[0] < s.length) {
                    val c = s[at[0]]
                    if (c == '}' && pluralArg >= 0) break
                    if (c == '#' && pluralArg >= 0) { flush(); out += Arg(pluralArg); at[0]++; continue }
                    if (c == '{') {
                        val simple = PLACEHOLDER.matchAt(s, at[0])
                        if (simple != null) {
                            flush(); out += Arg(simple.groupValues[1].toInt()); at[0] = simple.range.last + 1; continue
                        }
                        val head = PLURAL_HEAD.matchAt(s, at[0])
                        if (head != null) {
                            flush()
                            val index = head.groupValues[1].toInt()
                            at[0] = head.range.last + 1
                            val forms = LinkedHashMap<String, List<Part>>()
                            while (at[0] < s.length && s[at[0]] != '}') {
                                val nameStart = at[0]
                                while (at[0] < s.length && s[at[0]] != '{' && s[at[0]] != '}') at[0]++
                                val name = s.substring(nameStart, at[0]).trim()
                                if (at[0] >= s.length || s[at[0]] != '{') break
                                at[0]++ // {
                                forms[name] = parseParts(s, at, index)
                                at[0]++ // }
                            }
                            at[0]++ // the closing brace of the plural
                            out += Plural(index, forms)
                            continue
                        }
                    }
                    lit.append(c); at[0]++
                }
                flush()
                return out
            }

            fun render(parts: List<Part>, args: List<String>, language: String): String {
                val sb = StringBuilder()
                for (p in parts) when (p) {
                    is Lit -> sb.append(p.text)
                    is Arg -> sb.append(args.getOrElse(p.index) { "" })
                    is Plural -> {
                        val n = args.getOrNull(p.index)?.replace(",", "")?.replace(" ", "")?.toLongOrNull()
                        val chosen = p.forms[if (n == null) "other" else category(language, n)] ?: p.forms["other"] ?: emptyList()
                        sb.append(render(chosen, args, language))
                    }
                }
                return sb.toString()
            }
        }
    }

    /** The CLDR plural category of a whole number (Arabic has six, Russian four, French / Portuguese / Hindi count 0 as one, Indonesian and the East Asian languages have none) */
    fun category(language: String, n: Long): String = when (language) {
        "ar" -> when {
            n == 0L -> "zero"
            n == 1L -> "one"
            n == 2L -> "two"
            n % 100 in 3..10 -> "few"
            n % 100 in 11..99 -> "many"
            else -> "other"
        }
        "ru", "uk", "be" -> when {
            n % 10 == 1L && n % 100 != 11L -> "one"
            n % 10 in 2..4 && n % 100 !in 12..14 -> "few"
            else -> "many"
        }
        "fr", "pt", "hi" -> if (n == 0L || n == 1L) "one" else "other"
        "id", "ms", "ja", "ko", "zh", "vi", "th" -> "other"
        else -> if (n == 1L) "one" else "other"
    }

    /** Parses a catalog (tests) */
    internal fun parseCatalog(language: String, text: String): Catalog = Catalog.parse(language, text)
}
