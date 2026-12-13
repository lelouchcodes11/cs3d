package com.lagradost.desktop.res

import android.content.res.Configuration
import com.lagradost.cloudstream3.R
import com.lagradost.desktop.runtime.res.IndexedResourceTable
import com.lagradost.desktop.runtime.res.ResValue
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BinaryResourceTableEquivalenceTest {

    private class MemoryClassLoader(private val files: Map<String, ByteArray>) : ClassLoader(null) {
        override fun getResourceAsStream(name: String): InputStream? =
            files[name]?.let { ByteArrayInputStream(it) }
    }

    /**
     * Reconstructs the reference XML-backed `android-res/index.txt` + `values*` XML tree from the
     * exact same upstream `app/src/main/android-res` and 13 library AARs used by `GenerateAndroidR`.
     */
    private fun buildReferenceXmlTable(): IndexedResourceTable {
        val resDirPath = System.getProperty("cloudstream.android.res.dir")
            ?: error("Missing system property cloudstream.android.res.dir")
        val aarPaths = System.getProperty("cloudstream.android.library.aars")
            ?.split(File.pathSeparator)?.filter { it.isNotBlank() }.orEmpty()
        assertTrue(aarPaths.isNotEmpty(), "Expected cloudstream.android.library.aars to be populated")

        val typeIds = linkedMapOf(
            "anim" to 0x01, "array" to 0x02, "attr" to 0x03, "bool" to 0x04, "color" to 0x05, "dimen" to 0x06,
            "drawable" to 0x07, "font" to 0x08, "id" to 0x09, "integer" to 0x0a, "layout" to 0x0b, "menu" to 0x0c,
            "mipmap" to 0x0d, "navigation" to 0x0e, "plurals" to 0x0f, "raw" to 0x10, "string" to 0x11,
            "style" to 0x12, "xml" to 0x13, "animator" to 0x14, "interpolator" to 0x15, "transition" to 0x16, "fraction" to 0x17,
        )

        val mem = HashMap<String, ByteArray>()
        val valueFiles = sortedMapOf<String, MutableList<String>>()
        val files = HashMap<String, MutableList<String>>()

        // Same order as GenerateAndroidR: libraries reversed, then app sorted
        for (aarPath in aarPaths.reversed()) {
            val aar = File(aarPath)
            val tag = "lib-" + aar.name.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9]+"), "-")
            ZipFile(aar).use { zip ->
                for (entry in zip.entries().toList()) {
                    if (entry.isDirectory || !entry.name.startsWith("res/")) continue
                    val rel = entry.name.removePrefix("res/")
                    val dir = rel.substringBefore('/')
                    val file = rel.substringAfter('/')
                    val type = dir.substringBefore('-')
                    if (type == "values") {
                        val target = "$tag.xml"
                        mem["android-res/$dir/$target"] = zip.getInputStream(entry).use { it.readBytes() }
                        valueFiles.getOrPut(dir) { ArrayList() }.let { if (target !in it) it.add(target) }
                    } else if (typeIds.containsKey(type)) {
                        val n = file.substringBefore('.')
                        files.getOrPut("$type/$n") { ArrayList() }.let { if ("$dir/$file" !in it) it.add("$dir/$file") }
                    }
                }
            }
        }

        val resDir = File(resDirPath)
        resDir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".") && it.parentFile.parentFile == resDir }
            .sortedBy { "${it.parentFile.name}/${it.name}" }
            .forEach { f ->
                val dir = f.parentFile.name
                val file = f.name
                val type = dir.substringBefore('-')
                if (type == "values") {
                    mem["android-res/$dir/$file"] = f.readBytes()
                    valueFiles.getOrPut(dir) { ArrayList() }.let { if (file !in it) it.add(file) }
                } else if (typeIds.containsKey(type)) {
                    val n = file.substringBefore('.')
                    files.getOrPut("$type/$n") { ArrayList() }.let { if ("$dir/$file" !in it) it.add("$dir/$file") }
                }
            }

        fun score(path: String): Int {
            val qualifiers = path.substringBefore('/').split('-').drop(1)
            var s = 0
            for (q in qualifiers) {
                s += when {
                    q.matches(Regex("v\\d+")) -> q.drop(1).toInt().coerceAtMost(34)
                    q == "anydpi" -> 950
                    q == "nodpi" -> 900
                    q == "xxhdpi" -> 800
                    q == "xhdpi" -> 700
                    q == "xxxhdpi" -> 650
                    q == "hdpi" -> 600
                    q == "mdpi" -> 500
                    q == "ldpi" -> 400
                    else -> -100_000
                }
            }
            return s
        }

        // Build index.txt from the exact R.* fields compiled by GenerateAndroidR
        val index = StringBuilder()
        for (nested in R::class.java.declaredClasses) {
            val type = nested.simpleName
            if (type !in typeIds) continue
            for (field in nested.declaredFields) {
                if (!Modifier.isStatic(field.modifiers) || field.type != Int::class.javaPrimitiveType) continue
                val id = field.getInt(null)
                val name = field.name
                index.append(Integer.toHexString(id)).append(' ').append(type).append(' ').append(name)
                files["$type/$name"]?.maxByOrNull { score(it) }?.let { index.append(' ').append(it) }
                index.append('\n')
            }
        }
        for ((dir, list) in valueFiles) {
            index.append("#values ").append(dir).append(' ').append(list.joinToString(" ")).append('\n')
        }
        mem["android-res/index.txt"] = index.toString().toByteArray(Charsets.UTF_8)

        val table = IndexedResourceTable(MemoryClassLoader(mem))
        assertFalse(table.isBinaryMode, "Reference table must run in XML fallback mode")
        return table
    }

    private fun rFieldsOf(cls: Class<*>): List<Pair<String, Int>> =
        cls.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .map { it.name to it.getInt(null) }

    private fun assertResValueEquals(expected: ResValue?, actual: ResValue?, label: String) {
        if (expected == null) {
            assertNull(actual, "Expected null for $label, got $actual")
            return
        }
        assertNotNull(actual, "Expected $expected for $label, got null")
        assertEquals(expected.kind, actual.kind, "Kind mismatch for $label")
        assertEquals(expected.unit, actual.unit, "Unit mismatch for $label")
        when (expected.kind) {
            ResValue.Kind.STRING_ARRAY -> {
                val e = (expected.value as Array<*>).map { it.toString() }
                val a = (actual.value as Array<*>).map { it.toString() }
                assertEquals(e, a, "String array mismatch for $label")
            }
            ResValue.Kind.INT_ARRAY -> {
                val e = (expected.value as IntArray).toList()
                val a = (actual.value as IntArray).toList()
                assertEquals(e, a, "Int array mismatch for $label")
            }
            ResValue.Kind.PLURALS -> {
                val e = expected.plurals().mapValues { it.value.toString() }
                val a = actual.plurals().mapValues { it.value.toString() }
                assertEquals(e, a, "Plurals mismatch for $label")
            }
            ResValue.Kind.STRING -> assertEquals(expected.value.toString(), actual.value.toString(), "String mismatch for $label")
            else -> assertEquals(expected.value, actual.value, "Value mismatch for $label")
        }
    }

    @Test
    fun packagedResourcesContainCompiledBinariesAndNoRawValuesXml() {
        val cl = BinaryResourceTableEquivalenceTest::class.java.classLoader
        assertNotNull(cl.getResourceAsStream("android-res/index.bin"), "index.bin must be packaged")
        assertNotNull(cl.getResourceAsStream("android-res/attr-formats.bin"), "attr-formats.bin must be packaged")
        assertNotNull(cl.getResourceAsStream("android-res/values/values.bin"), "values/values.bin must be packaged")
        assertNotNull(cl.getResourceAsStream("android-res/values/styles.bin"), "values/styles.bin must be packaged")
        assertNull(cl.getResourceAsStream("android-res/index.txt"), "index.txt must not be packaged alongside index.bin")

        val genDir = System.getProperty("cloudstream.android.generated.res.dir")?.let(::File)
        assertNotNull(genDir, "cloudstream.android.generated.res.dir must be set")
        assertTrue(genDir.isDirectory, "Generated android-res directory must exist")
        val rawValuesXml = genDir.listFiles()
            ?.filter { it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) }
            ?.flatMap { dir -> dir.listFiles()?.filter { it.extension.equals("xml", ignoreCase = true) }.orEmpty() }
            .orEmpty()
        assertTrue(rawValuesXml.isEmpty(), "Raw values*/ XML files must not be duplicated into packaged resources: $rawValuesXml")
    }

    @Test
    fun binaryTableMatchesReferenceXmlParserAcrossAllResourcesAndConfigs() {
        val binTable = IndexedResourceTable(BinaryResourceTableEquivalenceTest::class.java.classLoader)
        assertTrue(binTable.isBinaryMode, "Packaged table must run in binary mode")
        val xmlTable = buildReferenceXmlTable()

        val configs = listOf(
            "default-en" to Configuration().apply { locale = Locale.ENGLISH; uiMode = Configuration.UI_MODE_NIGHT_NO },
            "night-en" to Configuration().apply { locale = Locale.ENGLISH; uiMode = Configuration.UI_MODE_NIGHT_YES },
            "fr-day" to Configuration().apply { locale = Locale.FRENCH; uiMode = Configuration.UI_MODE_NIGHT_NO },
            "fr-night" to Configuration().apply { locale = Locale.FRENCH; uiMode = Configuration.UI_MODE_NIGHT_YES },
            "es" to Configuration().apply { locale = Locale.forLanguageTag("es"); uiMode = Configuration.UI_MODE_NIGHT_NO },
            "ru" to Configuration().apply { locale = Locale.forLanguageTag("ru"); uiMode = Configuration.UI_MODE_NIGHT_NO },
            "ar" to Configuration().apply { locale = Locale.forLanguageTag("ar"); uiMode = Configuration.UI_MODE_NIGHT_NO },
            "ja" to Configuration().apply { locale = Locale.JAPANESE; uiMode = Configuration.UI_MODE_NIGHT_NO },
        )

        val valueClasses = listOf(
            "string" to R.string::class.java,
            "plurals" to R.plurals::class.java,
            "array" to R.array::class.java,
            "color" to R.color::class.java,
            "dimen" to R.dimen::class.java,
            "bool" to R.bool::class.java,
            "integer" to R.integer::class.java,
            "drawable" to R.drawable::class.java,
        )

        var checkedValues = 0
        for ((cfgName, cfg) in configs) {
            for ((typeName, cls) in valueClasses) {
                for ((name, id) in rFieldsOf(cls)) {
                    val expected = xmlTable.get(id, cfg)
                    val actual = binTable.get(id, cfg)
                    assertResValueEquals(expected, actual, "$cfgName:$typeName/$name")
                    checkedValues++
                }
            }
        }
        assertTrue(checkedValues > 10_000, "Expected to verify > 10,000 resource resolutions, checked $checkedValues")

        // Verify every style in R.style across default and night configs
        val styleConfigs = listOf(configs[0], configs[1])
        val styleFields = rFieldsOf(R.style::class.java)
        assertTrue(styleFields.isNotEmpty(), "Expected non-empty R.style")
        for ((cfgName, cfg) in styleConfigs) {
            for ((name, id) in styleFields) {
                val expected = xmlTable.getStyle(id, cfg)
                val actual = binTable.getStyle(id, cfg)
                assertEquals(expected.keys, actual.keys, "Style keys mismatch for $cfgName:style/$name")
                for ((attrId, expVal) in expected) {
                    assertResValueEquals(expVal, actual[attrId], "$cfgName:style/$name[attr=0x${Integer.toHexString(attrId)}]")
                }
            }
        }

        // Verify every attribute enum/flag map in R.attr
        val attrFields = rFieldsOf(R.attr::class.java)
        var nonEmptyAttrs = 0
        for ((name, _) in attrFields) {
            val expected = xmlTable.attrValues(name)
            val actual = binTable.attrValues(name)
            assertEquals(expected, actual, "attrValues mismatch for attr/$name")
            if (actual != null) nonEmptyAttrs++
        }
        assertTrue(nonEmptyAttrs > 50, "Expected > 50 attributes with enum/flag values, found $nonEmptyAttrs")
    }

    @Test
    fun binaryTableRetainsZeroDomDocumentsAndZeroStyleLoadsForValueLookups() {
        val table = IndexedResourceTable(BinaryResourceTableEquivalenceTest::class.java.classLoader)
        assertTrue(table.isBinaryMode)

        val config = Configuration().apply {
            locale = Locale.ENGLISH
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }

        // Typical cold startup lookups
        assertNotNull(table.get(R.string.dns_key, config))
        assertNotNull(table.get(R.string.enable_nsfw_on_providers_key, config))
        assertNotNull(table.get(R.string.show_trailers_key, config))
        assertNotNull(table.get(R.string.app_name, config))
        assertTrue(table.styleChunkLoadCounts().isEmpty(), "Value lookups must not load any style chunks")

        // warm(config) must warm only non-style values
        table.warm(config)
        assertTrue(table.styleChunkLoadCounts().isEmpty(), "warm() must not load any style chunks")
        assertTrue(table.valueChunkLoadCounts().isNotEmpty(), "warm() should load value chunks")

        // Walk the live object graph of IndexedResourceTable to verify zero DOM Documents/Elements retained
        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        visited[table] = true
        queue.add(table)
        var domDocs = 0
        var domElements = 0

        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (cur is Document) domDocs++
            if (cur is Element) domElements++
            if (cur is ClassLoader || cur is Class<*> || cur is String || cur is Number || cur is Boolean || cur is Enum<*>) continue
            val cls = cur.javaClass
            if (cls.isArray) {
                if (!cls.componentType.isPrimitive) {
                    val arr = cur as Array<*>
                    for (item in arr) {
                        if (item != null && visited.put(item, true) == null) queue.add(item)
                    }
                }
                continue
            }
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    val value = runCatching {
                        f.isAccessible = true
                        f.get(cur)
                    }.getOrNull() ?: continue
                    if (visited.put(value, true) == null) queue.add(value)
                }
                c = c.superclass
            }
        }

        assertEquals(0, domDocs, "IndexedResourceTable must retain zero org.w3c.dom.Document instances")
        assertEquals(0, domElements, "IndexedResourceTable must retain zero org.w3c.dom.Element instances")
    }
}
