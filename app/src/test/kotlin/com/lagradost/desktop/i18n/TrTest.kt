package com.lagradost.desktop.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TrTest {
    private val table = """
        # comment
        en	ar	tr
        Watch now	شاهد الآن	Şimdi izle
        Search {0} sources	ابحث في {0,plural,one{مصدر واحد}two{مصدرين}few{# مصادر}many{# مصدراً}other{# مصدر}}	{0} kaynakta ara
        E{0}	الحلقة {0}	B{0}
        Resume {0}	استئناف {0}	{0} devam et
        Library	المكتبة	Kütüphane
        Watching	أشاهده	İzleniyor
        {0} min ago	منذ {0} د	{0} dk önce
        Nothing from your list airs {0}	لا شيء من قائمتك يُعرض {0}	Listenizden {0} yayınlanan yok
        today	اليوم	bugün
        on {0}	يوم {0}	{0} günü
    """.trimIndent()

    private val ar get() = Tr.parseCatalog("ar", table)
    private val tr get() = Tr.parseCatalog("tr", table)

    @Test
    fun findsAnExactLineInTheColumnOfTheLanguage() {
        assertEquals("شاهد الآن", ar.translate("Watch now"))
        assertEquals("Şimdi izle", tr.translate("Watch now"))
        assertEquals("Not in the table", tr.translate("Not in the table"))
    }

    @Test
    fun fillsTheCutOutPiecesIntoTheTranslation() {
        assertEquals("12 kaynakta ara", tr.translate("Search 12 sources"))
        assertEquals("منذ 5 د", ar.translate("5 min ago"))
    }

    @Test
    fun arabicHasSixPluralForms() {
        val a = ar
        assertEquals("ابحث في مصدر واحد", a.translate("Search 1 sources"))
        assertEquals("ابحث في مصدرين", a.translate("Search 2 sources"))
        assertEquals("ابحث في 3 مصادر", a.translate("Search 3 sources"))
        assertEquals("ابحث في 10 مصادر", a.translate("Search 10 sources"))
        assertEquals("ابحث في 11 مصدراً", a.translate("Search 11 sources"))
        assertEquals("ابحث في 99 مصدراً", a.translate("Search 99 sources"))
        assertEquals("ابحث في 100 مصدر", a.translate("Search 100 sources"))
        assertEquals("zero", Tr.category("ar", 0))
        assertEquals("few", Tr.category("ar", 103))
        assertEquals("many", Tr.category("ar", 111))
        assertEquals("one", Tr.category("tr", 1))
        assertEquals("other", Tr.category("tr", 2))
        // Russian: 1, 21, 101 one; 2-4, 22-24 few; 0, 5-20, 25-30, 11-14 many
        assertEquals("one", Tr.category("ru", 21))
        assertEquals("few", Tr.category("ru", 3))
        assertEquals("few", Tr.category("ru", 102))
        assertEquals("many", Tr.category("ru", 0))
        assertEquals("many", Tr.category("ru", 11))
        assertEquals("many", Tr.category("ru", 14))
        assertEquals("many", Tr.category("ru", 25))
        // French, Portuguese and Hindi count 0 as one; Indonesian has no plural
        assertEquals("one", Tr.category("fr", 0))
        assertEquals("other", Tr.category("fr", 2))
        assertEquals("one", Tr.category("pt", 0))
        assertEquals("one", Tr.category("hi", 1))
        assertEquals("other", Tr.category("id", 1))
    }

    @Test
    fun aKeyWithHardlyAnyWordsOnlyTakesNumbers() {
        // "E{0}" is for E5; it must not take "Explore" and turn it into a translation of its own
        assertEquals("B5", tr.translate("E5"))
        assertEquals("Explore", tr.translate("Explore"))
    }

    @Test
    fun aLineOfSeveralPartsIsTranslatedPartByPart() {
        assertEquals("Kütüphane · İzleniyor", tr.translate("Library · Watching"))
        assertEquals("الحلقة 3 · المكتبة", ar.translate("E3 · Library"))
        assertEquals("Kütüphane: İzleniyor", tr.translate("Library: Watching"))
    }

    @Test
    fun theCutOutPiecesAreTranslatedOnTheirOwn() {
        // "today" and "on Monday" are texts of their own inside a longer line
        assertEquals("Listenizden bugün yayınlanan yok", tr.translate("Nothing from your list airs today"))
        assertEquals("لا شيء من قائمتك يُعرض يوم Monday", ar.translate("Nothing from your list airs on Monday"))
        assertEquals("استئناف الحلقة 4", ar.translate("Resume E4"))
    }

    @Test
    fun theRealCatalogIsConsistent() {
        for (language in listOf("ar", "tr", "es", "hi", "fr", "de", "pt", "ru", "id")) {
            val catalog = assertNotNull(Tr.Catalog.load(language), "no catalog for $language")
            assertTrue(catalog.exact.size > 800, "$language: only ${catalog.exact.size} exact lines")
            assertTrue(catalog.templates.size > 60, "$language: only ${catalog.templates.size} templates")
            assertEquals(mapOf("ar" to "المكتبة", "tr" to "Kütüphane", "es" to "Biblioteca", "hi" to "लाइब्रेरी", "fr" to "Bibliothèque", "de" to "Bibliothek", "pt" to "Biblioteca", "ru" to "Библиотека", "id" to "Pustaka")[language], catalog.translate("Library"))
        }
    }

    @Test
    fun theSandboxAndPerformanceMessagesAreTranslatedPieceByPiece() {
        for (language in listOf("ar", "tr", "es", "hi", "fr", "de", "pt", "ru", "id")) {
            val c = assertNotNull(Tr.Catalog.load(language), "no catalog for $language")
            for (text in listOf(
                "Foo was stopped from trying to run the program C:/x/cmd.exe. See Settings > General > Security.",
                "Stopped: end the app",
                "Would be stopped: read the file C:/Users/me/a.txt",
                "This PC: 7.9 GB memory, 8 processor threads.",
                "In use now: DIRECT3D",
                "The sandbox is on.",
                "Controls stay on screen (C to let them hide)",
            )) assertTrue(c.translate(text) != text, "$language: not translated: $text")
        }
        val es = assertNotNull(Tr.Catalog.load("es"))
        assertEquals("Se impidió que Foo intentara ejecutar el programa C:/x/cmd.exe. Consulta Ajustes > General > Seguridad.", es.translate("Foo was stopped from trying to run the program C:/x/cmd.exe. See Settings > General > Security."))
        assertEquals("Detenido: cerrar la aplicación", es.translate("Stopped: end the app"))
    }

    @Test
    fun everyRowOfTheTableHasTheSamePiecesInEveryLanguage() {
        val text = Tr::class.java.classLoader.getResourceAsStream("i18n/strings.tsv")!!.use { it.readBytes().toString(Charsets.UTF_8) }
        val header = text.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }.split('\t')
        assertEquals(listOf("en", "ar", "tr", "es", "hi", "fr", "de", "pt", "ru", "id"), header.take(10))
        val index = Regex("""\{(\d+)[,}]""")
        val seen = HashSet<String>()
        var rows = 0
        for (line in text.lineSequence().dropWhile { it.startsWith("#") || it.isBlank() }.drop(1)) {
            if (line.isBlank() || line.startsWith("#")) continue
            val cells = line.split('\t')
            assertEquals(header.size, cells.size, "wrong number of columns: $line")
            val key = cells[0]
            assertTrue(seen.add(key), "the same English text twice: $key")
            val want = index.findAll(key).map { it.groupValues[1] }.toSet()
            for (col in 1 until cells.size) {
                val value = cells[col]
                if (value.isEmpty()) continue
                val got = index.findAll(value).map { it.groupValues[1] }.toSet()
                assertTrue(want.containsAll(got), "${header[col]}: uses a piece the English text does not have: $key")
                assertEquals(value.count { it == '{' }, value.count { it == '}' }, "${header[col]}: unbalanced braces: $key")
                assertTrue(value.trim().isNotEmpty(), "${header[col]}: empty translation: $key")
            }
            rows++
        }
        assertTrue(rows > 1000, "only $rows rows")
    }

    /** Reference linear-scan matcher mirroring the original Catalog.lookup logic for equivalence testing. */
    private fun referenceLinearLookup(catalog: Tr.Catalog, text: String, depth: Int = 0): String {
        catalog.exact[text]?.let { return it }
        val trimmed = text.trim()
        if (trimmed != text && trimmed.isNotEmpty()) {
            val inner = referenceLinearLookup(catalog, trimmed, depth)
            if (inner != trimmed) return text.substringBefore(trimmed) + inner + text.substringAfterLast(trimmed)
        }
        if (text.endsWith("...")) catalog.exact[text.dropLast(3) + "…"]?.let { return it }
        for (t in catalog.templates) {
            val m = t.regex.matchEntire(text) ?: continue
            val args = Array(t.labels.maxOrNull()?.plus(1) ?: 0) { "" }
            t.labels.forEachIndexed { i, label ->
                val piece = m.groupValues[i + 1]
                args[label] = if (depth < 2) referenceLinearLookup(catalog, piece, depth + 1) else piece
            }
            return Tr.Catalog.render(t.value, args.toList(), catalog.language)
        }
        if (depth < 2) {
            for (sep in listOf("\n", " · ", " • ", " - ", ": ")) {
                if (!text.contains(sep)) continue
                val parts = text.split(sep)
                val done = parts.map { if (it.isBlank()) it else referenceLinearLookup(catalog, it, depth + 1) }
                if (done != parts) return done.joinToString(sep)
            }
        }
        return text
    }

    @Test
    fun indexedLookupMatchesLinearScanAcrossAllLocales() {
        val tsv = Tr::class.java.classLoader.getResourceAsStream("i18n/strings.tsv")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val placeholder = Regex("""\{(\d+)}""")
        val exactKeys = ArrayList<String>()
        val templateKeys = ArrayList<String>()
        for (raw in tsv.lineSequence().dropWhile { it.startsWith("#") || it.isBlank() }.drop(1)) {
            val line = raw.trimEnd('\r')
            if (line.isBlank() || line.startsWith("#")) continue
            val key = Tr.Catalog.unescape(line.substringBefore('\t'))
            if (placeholder.containsMatchIn(key)) templateKeys.add(key) else exactKeys.add(key)
        }
        assertTrue(exactKeys.size >= 1700, "expected >= 1700 exact keys, got ${exactKeys.size}")
        assertTrue(templateKeys.size >= 360, "expected >= 360 templates, got ${templateKeys.size}")

        val instantiatedTemplates = ArrayList<String>(templateKeys.size * 2)
        for ((idx, key) in templateKeys.withIndex()) {
            val numSample = when (idx % 6) {
                0 -> "0"
                1 -> "1"
                2 -> "2"
                3 -> "3"
                4 -> "11"
                else -> "42"
            }
            instantiatedTemplates.add(placeholder.replace(key, numSample))
            val textSample = if (idx % 2 == 0) "Library" else "Nova"
            instantiatedTemplates.add(placeholder.replace(key, textSample))
        }

        val compositeInputs = listOf(
            "  Library  ",
            "Loading...",
            "E3 · Library",
            "Library · Watching",
            "Library: Watching",
            "Resume E4 · Library",
            "Nothing from your list airs today",
            "Nothing from your list airs on Monday",
            "The Chronicles of Nova 1 - Season 2 · HD",
            "Attack on Titan: Final Season - Part 1",
            "Unknown Title • 2024 · Sub",
            "Foo - Library · Bar",
            "E12 - Watching",
            "Line 1\nLibrary\nE5",
        )

        val locales = listOf("ar", "tr", "es", "hi", "fr", "de", "pt", "ru", "id")
        for (language in locales) {
            val catalog = assertNotNull(Tr.Catalog.load(language), "no catalog for $language")
            for (t in catalog.templates) {
                assertTrue(t.anchor.isNotEmpty(), "$language: template missing literal anchor")
            }
            for (key in exactKeys) {
                assertEquals(referenceLinearLookup(catalog, key), catalog.translate(key), "$language exact mismatch: $key")
            }
            for (sample in instantiatedTemplates) {
                assertEquals(referenceLinearLookup(catalog, sample), catalog.translate(sample), "$language template mismatch: $sample")
            }
            for (sample in compositeInputs) {
                assertEquals(referenceLinearLookup(catalog, sample), catalog.translate(sample), "$language composite mismatch: $sample")
            }
        }
    }

    @Test
    fun lruCacheEvictsOldEntriesWithoutWipingHotLabels() {
        val catalog = assertNotNull(Tr.Catalog.load("es"))
        val hotLabels = listOf(
            "Library",
            "Watching",
            "Search 5 sources",
            "E3 · Library",
            "Loading...",
        )
        val expectedHot = hotLabels.associateWith { catalog.translate(it) }
        for (label in hotLabels) {
            assertTrue(catalog.isCached(label), "hot label should be cached initially: $label")
        }

        for (i in 0 until 10_000) {
            val title = "Uncached Catalog Movie #$i - Nova Cut · 4K"
            assertEquals(title, catalog.translate(title))
            if (i % 250 == 0) {
                for (label in hotLabels) {
                    assertEquals(expectedHot[label], catalog.translate(label))
                }
            }
            if (i >= Tr.Catalog.MAX_CACHE_SIZE) {
                assertEquals(Tr.Catalog.MAX_CACHE_SIZE, catalog.cacheSize(), "cache must stay bounded without wiping")
            }
        }

        assertEquals(Tr.Catalog.MAX_CACHE_SIZE, catalog.cacheSize())
        for (label in hotLabels) {
            assertTrue(catalog.isCached(label), "hot label should remain cached after 10,000 inserts: $label")
        }
        assertTrue(!catalog.isCached("Uncached Catalog Movie #0 - Nova Cut · 4K"), "oldest cold entry should have been evicted")
        assertTrue(catalog.isCached("Uncached Catalog Movie #9999 - Nova Cut · 4K"), "newest entry should remain cached")
    }

    @Test
    fun uncachedMultiSegmentLookupsStayWithinPerformanceBudget() {
        val warmupCatalog = assertNotNull(Tr.Catalog.load("es"))
        for (i in 0 until 200) {
            warmupCatalog.translate("Warmup Title $i - Part 1 · HD: Extended")
        }

        val catalog = assertNotNull(Tr.Catalog.load("es"))
        val titles = Array(1000) { i ->
            "The Chronicles of Nova $i - Season 2 · Part 1: Extended"
        }
        val startNs = System.nanoTime()
        var sink = 0
        for (title in titles) {
            sink += catalog.translate(title).length
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertTrue(sink > 0)
        assertTrue(
            elapsedMs < 150.0,
            "1,000 uncached multi-segment titles took ${"%.2f".format(elapsedMs)} ms (budget < 150 ms; linear scan is ~850 ms)",
        )
    }
}
