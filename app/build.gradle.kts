import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-Xjvm-default=all",
            "-opt-in=com.lagradost.cloudstream3.InternalAPI",
            "-opt-in=com.lagradost.cloudstream3.Prerelease",
            "-Xcontext-parameters",
            // lambdas and SAM conversions as plain classes (they come from the class-data-sharing archive) instead of invokedynamic, which links at run time: a cold start spent seconds on it
            "-Xlambdas=class",
            "-Xsam-conversions=class",
            "-Xstring-concat=inline",
        )
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
}

/** The CloudStream engine this app is built on: extensions look at it (BuildConfig.VERSION_NAME), so it follows upstream */
val appVersion = "4.9.1"

/** This desktop app's own release version: the installer, the About page and the update checker (a GitHub release tag `v<this>`) */
val desktopVersion = "1.6.1"
/** Numeric MAJOR.MINOR.PATCH for jpackage/MSI metadata (Windows PE/MSI versions reject suffixes such as -beta.1) */
val desktopNumericVersion = desktopVersion.substringBefore('-')

/**
 * Generates com.lagradost.cloudstream3.R and packages the resources: the Android libraries' res/
 * (Material, AppCompat, ... from their AARs, like the Android build merges them) under the upstream
 * app's res/ folder, which wins. Values are resolved at runtime from the packaged XML files (every
 * qualifier folder) through an index written next to them.
 */
abstract class GenerateAndroidR : DefaultTask() {
    @get:InputDirectory
    abstract val resDir: DirectoryProperty

    /** Library AARs, highest priority first */
    @get:InputFiles
    abstract val libraries: ConfigurableFileCollection

    /** Libraries used as code (their classes run on the compat views): R classes from their R.txt */
    @get:InputFiles
    abstract val codeLibraries: ConfigurableFileCollection

    /** R classes only (no bytecode) for library packages upstream code refers to */
    @get:InputFiles
    abstract val rLibraries: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val sourceOut: DirectoryProperty

    @get:OutputDirectory
    abstract val resourceOut: DirectoryProperty

    private val typeIds = linkedMapOf(
        "anim" to 0x01, "array" to 0x02, "attr" to 0x03, "bool" to 0x04, "color" to 0x05, "dimen" to 0x06,
        "drawable" to 0x07, "font" to 0x08, "id" to 0x09, "integer" to 0x0a, "layout" to 0x0b, "menu" to 0x0c,
        "mipmap" to 0x0d, "navigation" to 0x0e, "plurals" to 0x0f, "raw" to 0x10, "string" to 0x11,
        "style" to 0x12, "xml" to 0x13, "animator" to 0x14, "interpolator" to 0x15, "transition" to 0x16, "fraction" to 0x17,
    )

    private val keywords = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is",
        "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof",
        "val", "var", "when", "while"
    )

    /** One res/ tree: entries relative to res/ ("drawable-v21/x.xml") with their bytes */
    private class Source(val tag: String, val entries: List<Pair<String, () -> ByteArray>>)

    private sealed class RawValueEntry {
        class Str(val text: String) : RawValueEntry()
        class Plurals(val items: List<Pair<String, String>>) : RawValueEntry()
        class Arr(val isInt: Boolean, val items: List<String>) : RawValueEntry()
        class Typed(val raw: String) : RawValueEntry()
        class BoolVal(val raw: String) : RawValueEntry()
    }

    private class RawStyleEntry(
        val parentName: String?,
        val items: List<Pair<String, String>>,
    )

    private class ParsedQualifiers(
        val language: String?, val region: String?, val night: Boolean?, val version: Int,
        val orientation: Int, val sw: Int, val w: Int, val h: Int,
    )

    private fun parseQualifiers(folder: String): ParsedQualifiers? {
        var language: String? = null
        var region: String? = null
        var night: Boolean? = null
        var version = 0
        var orientation = 0
        var sw = 0
        var w = 0
        var h = 0
        val parts = folder.split('-').drop(1)
        var i = 0
        while (i < parts.size) {
            val q = parts[i]
            when {
                q.startsWith("b+") -> {
                    val sub = q.removePrefix("b+").split('+')
                    language = sub[0]
                    region = sub.getOrNull(1)
                }
                q.matches(Regex("[a-z]{2,3}")) && language == null && q !in setOf("land", "port", "night", "notnight", "ldltr", "ldrtl", "car", "desk", "watch", "television", "appliance", "vrheadset") -> {
                    language = q
                    if (i + 1 < parts.size && parts[i + 1].matches(Regex("r[A-Z]{2}"))) {
                        region = parts[i + 1].drop(1)
                        i++
                    }
                }
                q == "night" -> night = true
                q == "notnight" -> night = false
                q == "land" -> orientation = 2 // Configuration.ORIENTATION_LANDSCAPE
                q == "port" -> orientation = 1 // Configuration.ORIENTATION_PORTRAIT
                q == "ldltr" -> {}
                q.matches(Regex("v\\d+")) -> version = q.drop(1).toInt()
                q.matches(Regex("sw\\d+dp")) -> sw = q.drop(2).dropLast(2).toInt()
                q.matches(Regex("w\\d+dp")) -> w = q.drop(1).dropLast(2).toInt()
                q.matches(Regex("h\\d+dp")) -> h = q.drop(1).dropLast(2).toInt()
                q in setOf("normal", "long", "notlong", "notround", "nokeys", "finger", "keyshidden") -> {}
                else -> return null
            }
            i++
        }
        return ParsedQualifiers(language, region, night, version, orientation, sw, w, h)
    }

    private fun textOf(e: Element): String {
        val raw = StringBuilder()
        fun collect(n: Node) {
            when (n.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> raw.append(n.nodeValue)
                Node.ELEMENT_NODE -> {
                    val children = n.childNodes
                    for (i in 0 until children.length) collect(children.item(i))
                }
            }
        }
        val children = e.childNodes
        for (i in 0 until children.length) collect(children.item(i))
        return aapt(raw.toString())
    }

    private fun aapt(s: String): String {
        val out = StringBuilder(s.length)
        var inQuotes = false
        var lastWasSpace = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val n = s[i + 1]
                    i++
                    when (n) {
                        'n' -> out.append('\n')
                        't' -> out.append('\t')
                        'u' -> if (i + 4 < s.length) {
                            out.append(s.substring(i + 1, i + 5).toInt(16).toChar())
                            i += 4
                        }
                        else -> out.append(n)
                    }
                    lastWasSpace = false
                }
                c == '"' -> inQuotes = !inQuotes
                !inQuotes && c.isWhitespace() -> {
                    if (!lastWasSpace) out.append(' ')
                    lastWasSpace = true
                }
                else -> {
                    out.append(c)
                    lastWasSpace = false
                }
            }
            i++
        }
        return out.toString().trim()
    }

    private fun writeBinString(out: DataOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun parseColorOrNull(s: String): Int? {
        val hex = s.removePrefix("#")
        fun hexDigit(c: Char): Int = Character.digit(c, 16)
        return when (hex.length) {
            3 -> {
                val r = hexDigit(hex[0]); val g = hexDigit(hex[1]); val b = hexDigit(hex[2])
                if (r < 0 || g < 0 || b < 0) null
                else (0xff shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17)
            }
            4 -> {
                val a = hexDigit(hex[0]); val r = hexDigit(hex[1]); val g = hexDigit(hex[2]); val b = hexDigit(hex[3])
                if (a < 0 || r < 0 || g < 0 || b < 0) null
                else (a * 17 shl 24) or (r * 17 shl 16) or (g * 17 shl 8) or (b * 17)
            }
            6 -> hex.toIntOrNull(16)?.let { (0xff shl 24) or it }
            8 -> hex.toLongOrNull(16)?.toInt()
            else -> null
        }
    }

    private val dimenRegex = Regex("^(-?[0-9]*\\.?[0-9]+)\\s*(dp|dip|sp|px|pt|in|mm)$")

    private fun parseDimensionOrNull(s: String): Pair<Float, Int>? {
        val m = dimenRegex.find(s) ?: return null
        val unit = when (m.groupValues[2]) {
            "dp", "dip" -> 1 // TypedValue.COMPLEX_UNIT_DIP
            "sp" -> 2        // TypedValue.COMPLEX_UNIT_SP
            "pt" -> 3        // TypedValue.COMPLEX_UNIT_PT
            "in" -> 4        // TypedValue.COMPLEX_UNIT_IN
            "mm" -> 5        // TypedValue.COMPLEX_UNIT_MM
            else -> 0        // TypedValue.COMPLEX_UNIT_PX
        }
        return m.groupValues[1].toFloat() to unit
    }

    private fun writeEncodedValue(out: DataOutputStream, raw: String, allIds: Map<String, Int>) {
        // Tag constants must match IndexedResourceTable
        val tagColor = 6
        val tagDimen = 7
        val tagInteger = 8
        val tagBool = 9
        val tagRef = 10
        val tagFwRef = 11
        val tagAttr = 12
        val tagFwAttr = 13
        val tagRawString = 14

        if (raw.startsWith("@")) {
            if (raw == "@null" || raw == "@empty") {
                out.writeByte(tagRef); out.writeInt(0); return
            }
            val body = raw.removePrefix("@").removePrefix("+").removePrefix("*")
            if (body.startsWith("android:")) {
                val ref = body.removePrefix("android:")
                out.writeByte(tagFwRef)
                writeBinString(out, ref.substringBefore('/'))
                writeBinString(out, ref.substringAfter('/'))
                writeBinString(out, raw)
                return
            }
            val ref = body.substringAfter(':')
            val id = allIds[ref.substringBefore('/') + "/" + ref.substringAfter('/').replace('.', '_')] ?: 0
            if (id != 0) {
                out.writeByte(tagRef); out.writeInt(id)
            } else {
                out.writeByte(tagRawString); writeBinString(out, raw)
            }
            return
        }
        if (raw.startsWith("?")) {
            val body = raw.removePrefix("?")
            val name = body.substringAfterLast('/').substringAfterLast(':')
            if (body.startsWith("android:")) {
                out.writeByte(tagFwAttr); writeBinString(out, name)
            } else {
                out.writeByte(tagAttr); out.writeInt(allIds["attr/$name"] ?: 0)
            }
            return
        }
        if (raw.startsWith("#")) {
            val argb = parseColorOrNull(raw)
            if (argb != null) {
                out.writeByte(tagColor); out.writeInt(argb); return
            }
        }
        parseDimensionOrNull(raw)?.let { (v, unit) ->
            out.writeByte(tagDimen); out.writeFloat(v); out.writeByte(unit); return
        }
        raw.toIntOrNull()?.let {
            out.writeByte(tagInteger); out.writeInt(it); return
        }
        if (raw == "true" || raw == "false") {
            out.writeByte(tagBool); out.writeByte(if (raw == "true") 1 else 0); return
        }
        out.writeByte(tagRawString); writeBinString(out, raw)
    }

    @TaskAction
    fun generate() {
        val sources = ArrayList<Source>()
        // lowest priority first: the last library, ..., the first library, then the app
        for (aar in libraries.files.toList().reversed()) {
            val zip = ZipFile(aar)
            val tag = "lib-" + aar.name.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9]+"), "-")
            val entries = zip.entries().toList().filter { !it.isDirectory && it.name.startsWith("res/") }
                .map { e -> e.name.removePrefix("res/") to { zip.getInputStream(e).use { it.readBytes() } } }
            sources.add(Source(tag, entries))
        }
        val res = resDir.get().asFile
        sources.add(Source("app", res.walkTopDown().filter { it.isFile && !it.name.startsWith(".") && it.parentFile.parentFile == res }
            .sortedBy { "${it.parentFile.name}/${it.name}" }
            .map { f -> "${f.parentFile.name}/${f.name}" to { f.readBytes() } }.toList()))

        val out = File(resourceOut.get().asFile, "android-res")
        out.deleteRecursively()
        out.mkdirs()
        val names = typeIds.keys.associateWith { sortedSetOf<String>() }.toMutableMap()
        val styleables = LinkedHashMap<String, MutableList<String>>() // name -> attr refs ("android:x" or "x")
        val files = HashMap<String, MutableList<String>>() // "type/name" -> packaged paths
        val folderValues = sortedMapOf<String, LinkedHashMap<String, RawValueEntry>>() // dir -> ("type/name" -> value)
        val folderStyles = sortedMapOf<String, LinkedHashMap<String, RawStyleEntry>>() // dir -> (name -> style)
        val attrFormats = LinkedHashMap<String, LinkedHashMap<String, Int>>() // default values/ attr enum/flag maps
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        val builder = dbf.newDocumentBuilder()
        val idRef = Regex("@\\+id/([A-Za-z0-9_.]+)")

        fun extractPlurals(el: Element): RawValueEntry.Plurals {
            val items = el.getElementsByTagName("item")
            val list = ArrayList<Pair<String, String>>(items.length)
            for (k in 0 until items.length) {
                val item = items.item(k) as Element
                list.add(item.getAttribute("quantity") to textOf(item))
            }
            return RawValueEntry.Plurals(list)
        }

        fun extractArray(el: Element, isInt: Boolean): RawValueEntry.Arr {
            val items = el.getElementsByTagName("item")
            val list = ArrayList<String>(items.length)
            for (k in 0 until items.length) {
                list.add(textOf(items.item(k) as Element))
            }
            return RawValueEntry.Arr(isInt, list)
        }

        fun extractStyle(el: Element): RawStyleEntry {
            val rawParent = if (el.hasAttribute("parent")) el.getAttribute("parent") else null
            val parentName = when {
                rawParent != null -> rawParent.takeIf { s -> s.isNotEmpty() }
                    ?.removePrefix("@style/")?.removePrefix("@android:style/")?.removePrefix("android:")
                    ?.takeIf { !rawParent.contains("android:") }
                el.getAttribute("name").contains('.') -> el.getAttribute("name").substringBeforeLast('.')
                else -> null
            }
            val items = el.getElementsByTagName("item")
            val pairs = ArrayList<Pair<String, String>>(items.length)
            for (k in 0 until items.length) {
                val item = items.item(k) as Element
                pairs.add(item.getAttribute("name") to item.textContent.trim())
            }
            return RawStyleEntry(parentName, pairs)
        }

        for (src in sources) {
            for ((rel, bytes) in src.entries) {
                val dir = rel.substringBefore('/')
                val file = rel.substringAfter('/')
                val type = dir.substringBefore('-')
                if (type == "values") {
                    val data = bytes()
                    val doc = try {
                        builder.parse(ByteArrayInputStream(data))
                    } catch (e: Exception) {
                        continue
                    }
                    if (dir == "values") {
                        val attrs = doc.getElementsByTagName("attr")
                        for (i in 0 until attrs.length) {
                            val a = attrs.item(i) as Element
                            val values = LinkedHashMap<String, Int>()
                            val kids = a.childNodes
                            for (j in 0 until kids.length) {
                                val k = kids.item(j) as? Element ?: continue
                                if (k.tagName != "enum" && k.tagName != "flag") continue
                                val v = k.getAttribute("value").trim()
                                values[k.getAttribute("name")] = (if (v.startsWith("0x") || v.startsWith("0X")) v.substring(2).toLong(16) else v.toLong()).toInt()
                            }
                            if (values.isNotEmpty()) attrFormats[a.getAttribute("name").substringAfter(':')] = values
                        }
                    }
                    val dirVals = folderValues.getOrPut(dir) { LinkedHashMap() }
                    val dirStyles = folderStyles.getOrPut(dir) { LinkedHashMap() }
                    val nodes = doc.documentElement.childNodes
                    for (i in 0 until nodes.length) {
                        val e = nodes.item(i) as? Element ?: continue
                        val n = e.getAttribute("name").replace('.', '_')
                        if (n.isEmpty()) continue
                        when (e.tagName) {
                            "string" -> {
                                names["string"]!!.add(n)
                                dirVals["string/$n"] = RawValueEntry.Str(textOf(e))
                            }
                            "plurals" -> {
                                names["plurals"]!!.add(n)
                                dirVals["plurals/$n"] = extractPlurals(e)
                            }
                            "string-array", "integer-array", "array" -> {
                                names["array"]!!.add(n)
                                dirVals["array/$n"] = extractArray(e, e.tagName == "integer-array")
                            }
                            "color" -> {
                                names["color"]!!.add(n)
                                dirVals["color/$n"] = RawValueEntry.Typed(e.textContent.trim())
                            }
                            "dimen" -> {
                                names["dimen"]!!.add(n)
                                dirVals["dimen/$n"] = RawValueEntry.Typed(e.textContent.trim())
                            }
                            "integer" -> {
                                names["integer"]!!.add(n)
                                dirVals["integer/$n"] = RawValueEntry.Typed(e.textContent.trim())
                            }
                            "bool" -> {
                                names["bool"]!!.add(n)
                                dirVals["bool/$n"] = RawValueEntry.BoolVal(e.textContent.trim())
                            }
                            "fraction" -> {
                                names["fraction"]!!.add(n)
                                dirVals["fraction/$n"] = RawValueEntry.Typed(e.textContent.trim())
                            }
                            "style" -> {
                                names["style"]!!.add(n)
                                dirStyles[n] = extractStyle(e)
                            }
                            "attr" -> {
                                if (!e.getAttribute("name").contains(':')) names["attr"]!!.add(n)
                                val children = e.childNodes
                                for (j in 0 until children.length) {
                                    val c = children.item(j) as? Element ?: continue
                                    if (c.tagName == "enum" || c.tagName == "flag") {
                                        val cn = c.getAttribute("name").replace('.', '_')
                                        if (cn.isNotEmpty()) names["id"]!!.add(cn)
                                    }
                                }
                            }
                            "declare-styleable" -> {
                                val list = styleables.getOrPut(n) { ArrayList() }
                                val attrs = e.getElementsByTagName("attr")
                                for (j in 0 until attrs.length) {
                                    val ae = attrs.item(j) as Element
                                    val an = ae.getAttribute("name")
                                    if (!an.contains(':')) names["attr"]!!.add(an)
                                    if (an !in list) list.add(an)
                                    val children = ae.childNodes
                                    for (k in 0 until children.length) {
                                        val c = children.item(k) as? Element ?: continue
                                        if (c.tagName == "enum" || c.tagName == "flag") {
                                            val cn = c.getAttribute("name").replace('.', '_')
                                            if (cn.isNotEmpty()) names["id"]!!.add(cn)
                                        }
                                    }
                                }
                            }
                            "item" -> {
                                val t = e.getAttribute("type")
                                if (t in typeIds) names[t]!!.add(n)
                                when (t) {
                                    "string" -> dirVals["string/$n"] = RawValueEntry.Str(textOf(e))
                                    "plurals" -> dirVals["plurals/$n"] = extractPlurals(e)
                                    "array" -> dirVals["array/$n"] = extractArray(e, false)
                                    "color", "dimen", "integer", "fraction", "drawable" ->
                                        dirVals["$t/$n"] = RawValueEntry.Typed(e.textContent.trim())
                                    "bool" -> dirVals["bool/$n"] = RawValueEntry.BoolVal(e.textContent.trim())
                                    "style" -> dirStyles[n] = extractStyle(e)
                                }
                            }
                            "drawable" -> {
                                names["drawable"]!!.add(n)
                                dirVals["drawable/$n"] = RawValueEntry.Typed(e.textContent.trim())
                            }
                        }
                    }
                } else if (typeIds.containsKey(type)) {
                    val data = bytes()
                    File(out, "$dir/$file").apply { parentFile.mkdirs() }.writeBytes(data)
                    val n = file.substringBefore('.')
                    names[type]!!.add(n)
                    files.getOrPut("$type/$n") { ArrayList() }.let { if ("$dir/$file" !in it) it.add("$dir/$file") }
                    if (file.endsWith(".xml") && (type == "layout" || type == "menu" || type == "navigation")) {
                        idRef.findAll(String(data)).forEach { names["id"]!!.add(it.groupValues[1].replace('.', '_')) }
                    }
                }
            }
        }

        // The file a (type, name) resolves to: unqualified or API qualified folders (highest API),
        // bitmaps from the densest folder up to xxhdpi; other qualifiers only when nothing else exists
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

        // Collect all resource names from library R.txt files so every declared field gets a valid non-zero id
        for (aar in (libraries.files + codeLibraries.files + rLibraries.files).distinct()) {
            ZipFile(aar).use { zip ->
                val rtxtEntry = zip.getEntry("R.txt") ?: return@use
                val text = String(zip.getInputStream(rtxtEntry).readBytes())
                for (line in text.lines()) {
                    val p = line.split(' ')
                    if (p.size >= 3 && p[0] == "int") {
                        val t = p[1]
                        val n = p[2].replace('.', '_')
                        if (t in typeIds && !n.contains(':')) {
                            names[t]?.add(n)
                        }
                    }
                }
            }
        }

        // Framework attributes of styleables get ids of android.R.attr (or stable made up ones)
        val frameworkAttrs = sortedSetOf<String>()
        styleables.values.forEach { l -> l.filter { it.startsWith("android:") }.forEach { frameworkAttrs.add(it.removePrefix("android:")) } }

        val src = StringBuilder()
        src.append("// Generated from app/src/main/android-res and the Android libraries' resources, do not edit\n")
        src.append("@file:Suppress(\"ClassName\", \"unused\", \"ObjectPropertyName\")\n\n")
        src.append("package com.lagradost.cloudstream3\n\n")
        src.append("object R {\n")
        val attrIds = HashMap<String, Int>()
        val allIds = HashMap<String, Int>()
        val bestPaths = HashMap<String, String>()
        for ((type, typeId) in typeIds) {
            val entries = names[type]!!
            if (entries.isEmpty()) continue
            src.append("    object $type {\n")
            entries.forEachIndexed { i, n ->
                val id = (0x7f shl 24) or (typeId shl 16) or i
                allIds["$type/$n"] = id
                if (type == "attr") attrIds[n] = id
                val kn = if (n in keywords) "`$n`" else n
                src.append("        const val $kn: Int = 0x${Integer.toHexString(id)}\n")
                files["$type/$n"]?.maxByOrNull { score(it) }?.let { bestPaths["$type/$n"] = it }
            }
            src.append("    }\n")
        }
        src.append("    object styleable {\n")
        for ((name, attrs) in styleables) {
            val ids = attrs.map { a ->
                if (a.startsWith("android:")) "com.lagradost.desktop.runtime.res.FrameworkResources.attrId(\"${a.removePrefix("android:")}\")"
                else "0x" + Integer.toHexString(attrIds[a] ?: 0)
            }
            src.append("        @JvmField val $name: IntArray = intArrayOf(${ids.joinToString(", ")})\n")
            attrs.forEachIndexed { i, a -> src.append("        const val ${name}_${a.replace(':', '_')}: Int = $i\n") }
        }
        src.append("    }\n")
        src.append("}\n")

        val outDir = File(sourceOut.get().asFile, "com/lagradost/cloudstream3")
        outDir.mkdirs()
        File(outDir, "R.kt").writeText(src.toString())

        // Write per-folder binary chunks (values.bin and styles.bin) and collect matchable folder metadata
        val magicIndex = 0x43535249 // "CSRI"
        val magicValues = 0x43535256 // "CSRV"
        val magicStyles = 0x43535253 // "CSRS"
        val magicAttrs = 0x43535241 // "CSRA"
        val formatVersion = 2

        val allDirs = (folderValues.keys + folderStyles.keys).toSortedSet()
        class FolderMeta(val dir: String, val flags: Int, val valueTypeMask: Int, val q: ParsedQualifiers)
        val folderMeta = ArrayList<FolderMeta>()

        for (dir in allDirs) {
            val q = parseQualifiers(dir) ?: continue
            val rawVals = folderValues[dir].orEmpty()
            val resolvedVals = ArrayList<Pair<Int, RawValueEntry>>(rawVals.size)
            var valueTypeMask = 0
            for ((key, v) in rawVals) {
                val id = allIds[key] ?: continue
                resolvedVals.add(id to v)
                valueTypeMask = valueTypeMask or (1 shl ((id ushr 16) and 0xff))
            }
            resolvedVals.sortBy { it.first }

            val rawSts = folderStyles[dir].orEmpty()
            val resolvedSts = ArrayList<Pair<Int, RawStyleEntry>>(rawSts.size)
            for ((sName, s) in rawSts) {
                val id = allIds["style/$sName"] ?: continue
                resolvedSts.add(id to s)
            }
            resolvedSts.sortBy { it.first }

            var flags = 0
            if (resolvedVals.isNotEmpty()) {
                flags = flags or 0x01
                val vf = File(out, "$dir/values.bin").apply { parentFile.mkdirs() }
                val payloadStart = 4 + 2 + 4 + resolvedVals.size * 8
                val offsets = IntArray(resolvedVals.size)
                val payloadBuf = ByteArrayOutputStream(resolvedVals.size * 32)
                DataOutputStream(payloadBuf).use { pdos ->
                    for (idx in resolvedVals.indices) {
                        offsets[idx] = payloadStart + payloadBuf.size()
                        val entry = resolvedVals[idx].second
                        when (entry) {
                            is RawValueEntry.Str -> {
                                pdos.writeByte(1) // TAG_STRING
                                writeBinString(pdos, entry.text)
                            }
                            is RawValueEntry.Plurals -> {
                                pdos.writeByte(2) // TAG_PLURALS
                                pdos.writeShort(entry.items.size)
                                for ((qty, txt) in entry.items) {
                                    writeBinString(pdos, qty)
                                    writeBinString(pdos, txt)
                                }
                            }
                            is RawValueEntry.Arr -> {
                                if (!entry.isInt) {
                                    pdos.writeByte(3) // TAG_STRING_ARRAY
                                    pdos.writeShort(entry.items.size)
                                    for (txt in entry.items) writeBinString(pdos, txt)
                                } else if (entry.items.any { it.startsWith("@string/") }) {
                                    pdos.writeByte(4) // TAG_INT_ARRAY_REFS
                                    pdos.writeShort(entry.items.size)
                                    for (txt in entry.items) writeBinString(pdos, txt)
                                } else {
                                    pdos.writeByte(5) // TAG_INT_ARRAY
                                    pdos.writeShort(entry.items.size)
                                    for (txt in entry.items) pdos.writeInt(txt.trim().toIntOrNull() ?: 0)
                                }
                            }
                            is RawValueEntry.Typed -> writeEncodedValue(pdos, entry.raw, allIds)
                            is RawValueEntry.BoolVal -> {
                                val raw = entry.raw
                                if (raw.startsWith("@")) {
                                    if (raw == "@null" || raw == "@empty") {
                                        pdos.writeByte(10); pdos.writeInt(0) // TAG_REF
                                    } else {
                                        val body = raw.removePrefix("@").removePrefix("+").removePrefix("*")
                                        if (body.startsWith("android:")) {
                                            val ref = body.removePrefix("android:")
                                            pdos.writeByte(11) // TAG_FW_REF
                                            writeBinString(pdos, ref.substringBefore('/'))
                                            writeBinString(pdos, ref.substringAfter('/'))
                                            writeBinString(pdos, raw)
                                        } else {
                                            val ref = body.substringAfter(':')
                                            val refId = allIds[ref.substringBefore('/') + "/" + ref.substringAfter('/').replace('.', '_')] ?: 0
                                            if (refId != 0) {
                                                pdos.writeByte(10); pdos.writeInt(refId) // TAG_REF
                                            } else {
                                                pdos.writeByte(9); pdos.writeByte(0) // TAG_BOOL(false)
                                            }
                                        }
                                    }
                                } else {
                                    pdos.writeByte(9); pdos.writeByte(if (raw == "true") 1 else 0) // TAG_BOOL
                                }
                            }
                        }
                    }
                }
                DataOutputStream(BufferedOutputStream(vf.outputStream(), 16384)).use { dos ->
                    dos.writeInt(magicValues)
                    dos.writeShort(formatVersion)
                    dos.writeInt(resolvedVals.size)
                    for ((id, _) in resolvedVals) dos.writeInt(id)
                    for (off in offsets) dos.writeInt(off)
                    dos.write(payloadBuf.toByteArray())
                }
            }
            if (resolvedSts.isNotEmpty()) {
                flags = flags or 0x02
                val sf = File(out, "$dir/styles.bin").apply { parentFile.mkdirs() }
                DataOutputStream(BufferedOutputStream(sf.outputStream(), 16384)).use { dos ->
                    dos.writeInt(magicStyles)
                    dos.writeShort(formatVersion)
                    dos.writeInt(resolvedSts.size)
                    for ((styleId, style) in resolvedSts) {
                        dos.writeInt(styleId)
                        val parentId = style.parentName?.let { allIds["style/${it.replace('.', '_')}"] } ?: 0
                        dos.writeInt(parentId)
                        val validItems = ArrayList<Triple<Boolean, Any, String>>(style.items.size)
                        for ((itemName, itemText) in style.items) {
                            if (itemName.startsWith("android:")) {
                                validItems.add(Triple(true, itemName.removePrefix("android:"), itemText))
                            } else {
                                val attrId = allIds["attr/" + itemName.substringAfter(':')] ?: 0
                                if (attrId != 0) validItems.add(Triple(false, attrId, itemText))
                            }
                        }
                        dos.writeShort(validItems.size)
                        for ((isFw, attrKey, itemText) in validItems) {
                            if (isFw) {
                                dos.writeByte(1) // ATTR_KIND_FW
                                writeBinString(dos, attrKey as String)
                            } else {
                                dos.writeByte(0) // ATTR_KIND_APP
                                dos.writeInt(attrKey as Int)
                            }
                            writeEncodedValue(dos, itemText, allIds)
                        }
                    }
                }
            }
            if (flags != 0) {
                folderMeta.add(FolderMeta(dir, flags, valueTypeMask, q))
            }
        }

        // Write android-res/index.bin
        DataOutputStream(BufferedOutputStream(File(out, "index.bin").outputStream(), 16384)).use { dos ->
            dos.writeInt(magicIndex)
            dos.writeShort(formatVersion)
            dos.writeInt(frameworkAttrs.size)
            for (fw in frameworkAttrs) writeBinString(dos, fw)

            val nonEmptyTypes = typeIds.entries.filter { names[it.key]!!.isNotEmpty() }
            dos.writeShort(nonEmptyTypes.size)
            for ((type, typeId) in nonEmptyTypes) {
                val entries = names[type]!!
                val hasPaths = entries.any { bestPaths.containsKey("$type/$it") }
                dos.writeByte(typeId)
                writeBinString(dos, type)
                dos.writeInt(entries.size)
                dos.writeByte(if (hasPaths) 1 else 0)
                val namesBuf = ByteArrayOutputStream(entries.size * 24)
                DataOutputStream(namesBuf).use { ndos ->
                    for (n in entries) writeBinString(ndos, n)
                }
                val namesBytes = namesBuf.toByteArray()
                dos.writeInt(namesBytes.size)
                dos.write(namesBytes)
                if (hasPaths) {
                    val pathsBuf = ByteArrayOutputStream(entries.size * 24)
                    DataOutputStream(pathsBuf).use { pdos ->
                        for (n in entries) writeBinString(pdos, bestPaths["$type/$n"].orEmpty())
                    }
                    val pathsBytes = pathsBuf.toByteArray()
                    dos.writeInt(pathsBytes.size)
                    dos.write(pathsBytes)
                }
            }

            dos.writeInt(folderMeta.size)
            for (fm in folderMeta) {
                val q = fm.q
                writeBinString(dos, fm.dir)
                dos.writeByte(fm.flags)
                dos.writeInt(fm.valueTypeMask)
                writeBinString(dos, q.language.orEmpty())
                writeBinString(dos, q.region.orEmpty())
                dos.writeByte(when (q.night) { true -> 1; false -> 0; null -> -1 })
                dos.writeShort(q.version)
                dos.writeByte(q.orientation)
                dos.writeShort(q.sw)
                dos.writeShort(q.w)
                dos.writeShort(q.h)
            }
        }

        // Write android-res/attr-formats.bin
        DataOutputStream(BufferedOutputStream(File(out, "attr-formats.bin").outputStream(), 16384)).use { dos ->
            dos.writeInt(magicAttrs)
            dos.writeShort(formatVersion)
            dos.writeInt(attrFormats.size)
            for ((attrName, map) in attrFormats) {
                writeBinString(dos, attrName)
                dos.writeShort(map.size)
                for ((k, v) in map) {
                    writeBinString(dos, k)
                    dos.writeInt(v)
                }
            }
        }

        // R classes of code libraries, with the ids of the merged resources (fields are read at runtime)
        fun libraryR(aar: File, zip: ZipFile) {
            run {
                val manifest = zip.getEntry("AndroidManifest.xml")?.let { e -> String(zip.getInputStream(e).readBytes()) } ?: return
                val pkg = Regex("package=\"([^\"]+)\"").find(manifest)?.groupValues?.get(1) ?: return
                val rtxt = zip.getEntry("R.txt")?.let { e -> String(zip.getInputStream(e).readBytes()) } ?: return
                val byType = LinkedHashMap<String, MutableList<String>>()
                val arrays = LinkedHashMap<String, MutableList<Pair<Int, String>>>()
                val arrayNames = rtxt.lines().filter { it.startsWith("int[] styleable ") }.map { it.split(' ')[2] }.sortedByDescending { it.length }
                for (line in rtxt.lines()) {
                    val p = line.split(' ')
                    if (p.size < 4) continue
                    if (p[0] == "int" && p[1] == "styleable") {
                        val owner = arrayNames.firstOrNull { p[2].startsWith(it + "_") } ?: continue
                        val attr = p[2].removePrefix(owner + "_")
                        arrays.getOrPut(owner) { ArrayList() }.add(p[3].toInt() to attr)
                    } else if (p[0] == "int") byType.getOrPut(p[1]) { ArrayList() }.add(p[2])
                }
                val nl = "\n"
                val sb = StringBuilder("// Generated from R.txt of ").append(aar.name).append(", do not edit").append(nl)
                sb.append("@file:Suppress(\"ClassName\", \"unused\", \"ObjectPropertyName\")").append(nl).append(nl)
                sb.append("pack" + "age ").append(pkg).append(nl).append(nl).append("object R {").append(nl)
                for ((type, list) in byType) {
                    sb.append("    object ").append(type).append(" {").append(nl)
                    for (n in list) sb.append("        @JvmField var ").append(n).append(": Int = 0x").append(Integer.toHexString(allIds["$type/$n"] ?: 0)).append(nl)
                    sb.append("    }").append(nl)
                }
                sb.append("    object styleable {").append(nl)
                for ((name, attrs) in arrays) {
                    val sorted = attrs.sortedBy { it.first }
                    val ids = sorted.map { (_, a) ->
                        if (a.startsWith("android_")) "com.lagradost.desktop.runtime.res.FrameworkResources.attrId(\"" + a.removePrefix("android_") + "\")"
                        else "0x" + Integer.toHexString(allIds["attr/$a"] ?: 0)
                    }
                    sb.append("        @JvmField var ").append(name).append(": IntArray = intArrayOf(").append(ids.joinToString(", ")).append(")").append(nl)
                    for ((i, a) in sorted) sb.append("        @JvmField var ").append(name).append("_").append(a).append(": Int = ").append(i).append(nl)
                }
                sb.append("    }").append(nl).append("}").append(nl)
                val dir = File(sourceOut.get().asFile, pkg.replace('.', '/'))
                dir.mkdirs()
                File(dir, "R.kt").writeText(sb.toString())
            }
        }
        for (aar in codeLibraries.files) ZipFile(aar).let { z -> try { libraryR(aar, z) } finally { z.close() } }
        for (aar in rLibraries.files) ZipFile(aar).let { z -> try { libraryR(aar, z) } finally { z.close() } }
    }
}

/** Android libraries whose resources the app uses (the upstream versions), as AARs */
val androidLibraryRes: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    androidLibraryRes("com.google.android.material:material:1.14.0@aar")
    androidLibraryRes("androidx.appcompat:appcompat:1.7.1@aar")
    androidLibraryRes("androidx.appcompat:appcompat-resources:1.7.1@aar")
    androidLibraryRes("androidx.preference:preference:1.2.1@aar")
    androidLibraryRes("androidx.media3:media3-ui:1.9.3@aar")
    androidLibraryRes("androidx.constraintlayout:constraintlayout:2.2.1@aar")
    androidLibraryRes("androidx.coordinatorlayout:coordinatorlayout:1.2.0@aar")
    androidLibraryRes("androidx.cardview:cardview:1.0.0@aar")
    androidLibraryRes("androidx.recyclerview:recyclerview:1.4.0@aar")
    androidLibraryRes("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0@aar")
    androidLibraryRes("androidx.viewpager2:viewpager2:1.1.0@aar")
    androidLibraryRes("androidx.core:core:1.18.0@aar")
    androidLibraryRes("com.facebook.shimmer:shimmer:0.5.0@aar")
}

/** Android libraries used as code on the compat views (layout only libraries) */
val androidCodeAars: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    androidCodeAars("androidx.constraintlayout:constraintlayout:2.2.1@aar")
}

/** classes.jar of the code libraries */
val extractCodeAars = tasks.register<Copy>("extractCodeAars") {
    from(androidCodeAars.elements.map { files -> files.map { f -> zipTree(f.asFile).matching { include("classes.jar") } } })
    into(layout.buildDirectory.dir("codeLibs"))
    eachFile { name = "constraintlayout.jar" }
}

dependencies {
    implementation(files(extractCodeAars.map { layout.buildDirectory.file("codeLibs/constraintlayout.jar") }).builtBy(extractCodeAars))
    implementation("androidx.constraintlayout:constraintlayout-core:1.1.1")
}

/** Library AARs whose R class is generated, without putting their bytecode on the classpath */
val androidRLibraries: Configuration by configurations.creating {
    isTransitive = false
    isCanBeConsumed = false
}

dependencies {
    androidRLibraries("com.google.android.material:material:1.14.0@aar")
    androidRLibraries("androidx.appcompat:appcompat:1.7.1@aar")
    androidRLibraries("androidx.preference:preference:1.2.1@aar")
    androidRLibraries("androidx.media3:media3-ui:1.9.3@aar")
    androidRLibraries("androidx.core:core:1.18.0@aar")
    androidRLibraries("androidx.recyclerview:recyclerview:1.4.0@aar")
    androidRLibraries("androidx.viewpager2:viewpager2:1.1.0@aar")
    androidRLibraries("androidx.coordinatorlayout:coordinatorlayout:1.2.0@aar")
    androidRLibraries("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0@aar")
    androidRLibraries("com.facebook.shimmer:shimmer:0.5.0@aar")
}

val generateAndroidR = tasks.register<GenerateAndroidR>("generateAndroidR") {
    resDir.set(layout.projectDirectory.dir("src/main/android-res"))
    libraries.from(androidLibraryRes)
    codeLibraries.from(androidCodeAars)
    rLibraries.from(androidRLibraries)
    sourceOut.set(layout.buildDirectory.dir("generated/androidR/kotlin"))
    resourceOut.set(layout.buildDirectory.dir("generated/androidR/resources"))
}

/** com.lagradost.cloudstream3.BuildConfig with the same fields as the Android build */
abstract class GenerateBuildConfig : DefaultTask() {
    @get:Input
    abstract val fields: MapProperty<String, String>

    @get:OutputDirectory
    abstract val out: DirectoryProperty

    @TaskAction
    fun generate() {
        val dir = File(out.get().asFile, "com/lagradost/cloudstream3")
        dir.mkdirs()
        val body = fields.get().entries.joinToString("\n") { (k, v) -> "  public static final $v;".replace("\$NAME", k) }
        File(dir, "BuildConfig.java").writeText(
            "// Generated, do not edit\npackage com.lagradost.cloudstream3;\n\npublic final class BuildConfig {\n$body\n  private BuildConfig() {}\n}\n"
        )
    }
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val requireSecrets = providers.gradleProperty("requireSecrets")
    .map { it.equals("true", ignoreCase = true) }
    .getOrElse(false)

fun secret(env: String, prop: String): String {
    val raw = System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProps.getProperty(prop)?.trim()?.takeIf { it.isNotEmpty() }
    val valid = raw?.takeUnless { it.equals("null", ignoreCase = true) }
    if (valid == null) {
        if (requireSecrets) {
            throw GradleException(
                "Missing required secret: set environment variable '$env' or local.properties key '$prop' (enforced by -PrequireSecrets=true)"
            )
        }
        return ""
    }
    return valid.replace("\\", "\\\\").replace("\"", "\\\"")
}

val simklClientIdSecret = secret("SIMKL_CLIENT_ID", "simkl.id")
val simklClientSecret = secret("SIMKL_CLIENT_SECRET", "simkl.secret")
val malKeySecret = secret("MAL_KEY", "mal.key")
val anilistKeySecret = secret("ANILIST_KEY", "anilist.key")

/**
 * Copies [app/src/shims/AndroidPropertyShims.kt.tmpl] into every package under
 * com.lagradost.cloudstream3 so upstream property syntax resolves without imports.
 */
abstract class GeneratePropertyShims : DefaultTask() {
    @get:InputFile
    abstract val template: RegularFileProperty

    @get:InputDirectory
    abstract val sourceRoot: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val root = sourceRoot.get().asFile
        val templateText = template.get().asFile.readText()
        if (!templateText.startsWith("package __PKG__")) {
            throw GradleException("AndroidPropertyShims.kt.tmpl must start with \"package __PKG__\"")
        }
        val ident = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val outRoot = outputDir.get().asFile
        outRoot.deleteRecursively()
        for (dir in root.walkTopDown().filter { it.isDirectory }) {
            val rel = dir.relativeTo(root).invariantSeparatorsPath
            val suffix = if (rel.isEmpty() || rel == ".") emptyList() else rel.split('/')
            if (suffix.any { !ident.matches(it) }) {
                throw GradleException("Not a Kotlin package directory: ${dir.path}")
            }
            val pkg = if (suffix.isEmpty()) "com.lagradost.cloudstream3" else "com.lagradost.cloudstream3." + suffix.joinToString(".")
            val dest = if (suffix.isEmpty()) File(outRoot, "com/lagradost/cloudstream3") else File(outRoot, "com/lagradost/cloudstream3/$rel")
            dest.mkdirs()
            File(dest, "AndroidPropertyShims.kt").writeText(
                templateText.replaceFirst("package __PKG__", "package $pkg"),
            )
        }
    }
}

val generatePropertyShims = tasks.register<GeneratePropertyShims>("generatePropertyShims") {
    template.set(layout.projectDirectory.file("src/shims/AndroidPropertyShims.kt.tmpl"))
    sourceRoot.set(layout.projectDirectory.dir("src/main/kotlin/com/lagradost/cloudstream3"))
    outputDir.set(layout.buildDirectory.dir("generated/propertyShims"))
}

val generateBuildConfig = tasks.register<GenerateBuildConfig>("generateBuildConfig") {
    fields.set(
        linkedMapOf(
            "DEBUG" to "boolean \$NAME = false",
            "APPLICATION_ID" to "String \$NAME = \"com.lagradost.cloudstream3\"",
            "BUILD_TYPE" to "String \$NAME = \"release\"",
            "FLAVOR" to "String \$NAME = \"stable\"",
            "VERSION_CODE" to "int \$NAME = 68",
            "VERSION_NAME" to "String \$NAME = \"$appVersion\"",
            "DESKTOP_VERSION" to "String \$NAME = \"$desktopVersion\"",
            "BUILD_DATE" to "long \$NAME = ${System.currentTimeMillis() / 86_400_000L * 86_400_000L}L",
            "SIMKL_CLIENT_ID" to "String \$NAME = \"$simklClientIdSecret\"",
            "SIMKL_CLIENT_SECRET" to "String \$NAME = \"$simklClientSecret\"",
            "MAL_KEY" to "String \$NAME = \"$malKeySecret\"",
            "ANILIST_KEY" to "String \$NAME = \"$anilistKeySecret\"",
        )
    )
    out.set(layout.buildDirectory.dir("generated/buildConfig/java"))
}

/**
 * Java view bindings for app/src/main/android-res/layout*. One class per layout name.
 * Configurations of the same layout merge; an id missing from some of them is left nullable
 * by omitting the null check (no nullability annotations, matching upstream call sites).
 */
abstract class GenerateViewBindings : DefaultTask() {
    @get:InputDirectory
    abstract val resDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val toolsNs = "http://schemas.android.com/tools"
    private val viewTags = setOf("View", "ViewStub", "SurfaceView", "TextureView")
    private val javaKeywords = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
        "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float",
        "for", "goto", "if", "implements", "import", "instanceof", "int", "interface", "long", "native",
        "new", "package", "private", "protected", "public", "return", "short", "static", "strictfp",
        "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
        "volatile", "while", "true", "false", "null",
    )

    private class IdRef(val name: String, val android: Boolean) {
        val key: String = (if (android) "a:" else "p:") + name
        fun r(): String = if (android) "android.R.id.$name" else "com.lagradost.cloudstream3.R.id.${name.replace('.', '_')}"
    }

    // Root ids are bound from rootView like AGP, since an <include android:id> replaces the root's id
    private val rootIds = HashMap<String, String>()

    private class Seen(val id: IdRef, val type: String, val includeLayout: String?)
    private class Field(val id: IdRef, val type: String, val includeLayout: String?, var hits: Int, val field: String)

    @TaskAction
    fun generate() {
        val res = resDir.get().asFile
        val byName = sortedMapOf<String, MutableList<File>>()
        res.listFiles()?.filter { it.isDirectory && it.name.startsWith("layout") }?.forEach { dir ->
            dir.listFiles()?.filter { it.isFile && it.extension.equals("xml", true) }?.forEach { file ->
                byName.getOrPut(file.nameWithoutExtension) { ArrayList() }.add(file)
            }
        }
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        val outRoot = outputDir.get().asFile
        outRoot.deleteRecursively()
        val outDir = File(outRoot, "com/lagradost/cloudstream3/databinding")
        outDir.mkdirs()
        val layouts = LinkedHashMap<String, List<Field>>()
        val roots = HashMap<String, String>()
        rootIds.clear()
        for ((name, files0) in byName) {
            val files = files0.sortedWith(compareBy({ it.parentFile.name.length }, { it.parentFile.name }))
            val docs = files.map { file ->
                val doc = try {
                    dbf.newDocumentBuilder().parse(file).documentElement
                } catch (e: Exception) {
                    throw GradleException("Cannot parse ${file.path}: ${e.message}")
                }
                logicalRoot(doc) to file
            }
            if (docs.any { ignored(it.first) }) continue
            val rootKinds = docs.map { rootKind(it.first) }
            if (rootKinds.toSet().size != 1) {
                throw GradleException("Layout $name has different roots: " + docs.zip(rootKinds).joinToString { "${it.first.second.parentFile.name}=${it.second}" })
            }
            roots[name] = rootKinds.first()
            val rootIdKeys = docs.map { if (it.first.localName == "merge") null else idOf(it.first)?.key }.toSet()
            if (rootIdKeys.size == 1 && rootIdKeys.first() != null) rootIds[name] = rootIdKeys.first()!!
            val merged = LinkedHashMap<String, Field>()
            for ((root, _) in docs) {
                val seen = ArrayList<Seen>()
                collect(root, seen)
                val unique = LinkedHashMap<String, Seen>()
                for (s in seen) {
                    val prev = unique[s.id.key]
                    if (prev == null) unique[s.id.key] = s
                    else if (prev.type != s.type) throw GradleException("Layout $name id ${s.id.name} has types ${prev.type} and ${s.type}")
                }
                for (s in unique.values) {
                    val field = fieldName(s.id.name)
                    val existing = merged[s.id.key]
                    if (existing == null) merged[s.id.key] = Field(s.id, s.type, s.includeLayout, 1, field)
                    else {
                        if (existing.type != s.type) throw GradleException("Layout $name id ${s.id.name} has types ${existing.type} and ${s.type}")
                        existing.hits++
                    }
                }
            }
            val fields = merged.values.toList()
            val dup = fields.groupBy { it.field }.filter { it.value.size > 1 }
            if (dup.isNotEmpty()) throw GradleException("Layout $name field names collide: ${dup.keys}")
            layouts[name] = fields
        }
        val home = layouts["fragment_home"] ?: throw GradleException("fragment_home binding was not generated")
        if (home.none { it.id.name == "home_root" }) throw GradleException("fragment_home is missing home_root")
        for ((name, fields) in layouts) {
            val root = roots[name] ?: throw GradleException("Missing root for $name")
            for (f in fields) {
                if (f.includeLayout != null && rootKindOfIncluded(f.includeLayout, roots) == null) {
                    throw GradleException("Layout $name includes missing layout ${f.includeLayout}")
                }
            }
            File(outDir, bindingName(name) + ".java").writeText(render(name, root, fields, filesOf(name, byName)))
        }
    }

    private fun filesOf(name: String, byName: Map<String, MutableList<File>>): Int = byName[name]?.size ?: 0

    private fun rootKindOfIncluded(layout: String, roots: Map<String, String>): String? = roots[layout]

    private fun logicalRoot(el: Element): Element {
        if (el.localName != "layout") return el
        val nodes = el.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i)
            if (child is Element && child.localName != "data") return child
        }
        throw GradleException("layout wrapper has no view")
    }

    private fun ignored(el: Element): Boolean = xmlAttr(el, toolsNs, "viewBindingIgnore") == "true"

    private fun rootKind(el: Element): String = if (el.localName == "merge") "merge" else viewType(el)

    private fun collect(el: Element, out: MutableList<Seen>) {
        val tag = el.localName ?: return
        if (tag == "requestFocus" || tag == "tag" || tag == "eat-comment" || tag == "fragment") return
        if (tag == "include") {
            val id = idOf(el)
            val layout = el.getAttribute("layout").removePrefix("@layout/").substringBefore('.')
            if (id != null && layout.isNotEmpty()) out.add(Seen(id, bindingName(layout), layout))
            return
        }
        if (tag != "merge") {
            val id = idOf(el)
            if (id != null) out.add(Seen(id, viewType(el), null))
        }
        val nodes = el.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i)
            if (child is Element) collect(child, out)
        }
    }

    private fun idOf(el: Element): IdRef? {
        val raw = xmlAttr(el, androidNs, "id")
        return when {
            raw.startsWith("@android:id/") -> IdRef(raw.removePrefix("@android:id/"), true)
            raw.startsWith("@+id/") || raw.startsWith("@id/") -> IdRef(raw.substringAfterLast('/'), false)
            else -> null
        }
    }

    private fun viewType(el: Element): String {
        val override = xmlAttr(el, toolsNs, "viewBindingType")
        if (override.isNotEmpty()) return override
        val tag = el.localName
        if (tag == "view") {
            val cls = el.getAttribute("class")
            return if (cls.isNotEmpty()) cls else "android.view.View"
        }
        if (tag.contains('.')) return tag
        if (tag == "WebView") return "android.webkit.WebView"
        if (tag in viewTags) return "android.view.$tag"
        return "android.widget.$tag"
    }

    private fun xmlAttr(el: Element, ns: String, local: String): String {
        val named = el.getAttributeNS(ns, local)
        if (!named.isNullOrEmpty()) return named
        val prefix = if (ns == androidNs) "android" else "tools"
        return el.getAttribute("$prefix:$local")
    }

    private fun bindingName(layout: String): String {
        val parts = layout.split('_').filter { it.isNotEmpty() }
        return parts.joinToString("") { it.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase() else ch.toString() } } + "Binding"
    }

    private fun fieldName(id: String): String {
        val parts = id.split('_').filter { it.isNotEmpty() }
        val raw = if (parts.isEmpty()) "view" else parts.mapIndexed { i, part ->
            if (i == 0) part else part.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase() else ch.toString() }
        }.joinToString("")
        val safe = if (raw[0].isDigit()) "_$raw" else raw
        return if (safe in javaKeywords) safe + "_" else safe
    }

    private fun render(name: String, rootKind: String, fields: List<Field>, fileCount: Int): String {
        val nl = "\n"
        val className = bindingName(name)
        val merge = rootKind == "merge"
        val rootType = if (merge) "android.view.ViewGroup" else rootKind
        val rootField = if (fields.any { it.field == "rootView" }) "bindingRoot" else "rootView"
        val sb = StringBuilder()
        sb.append("// Generated from layout resources by generateViewBindings. Do not edit.").append(nl)
        sb.append("pack").append("age com.lagradost.cloudstream3.databinding;").append(nl).append(nl)
        sb.append("import androidx.viewbinding.ViewBinding;").append(nl).append(nl)
        sb.append("public final class ").append(className).append(" implements ViewBinding {").append(nl)
        for (f in fields) {
            sb.append("    public final ").append(f.type).append(" ").append(f.field).append(";").append(nl)
        }
        sb.append("    private final ").append(rootType).append(" ").append(rootField).append(";").append(nl).append(nl)
        sb.append("    private ").append(className).append("(").append(rootType).append(" ").append(rootField)
        for (f in fields) sb.append(", ").append(f.type).append(" ").append(f.field)
        sb.append(") {").append(nl)
        sb.append("        this.").append(rootField).append(" = ").append(rootField).append(";").append(nl)
        for (f in fields) sb.append("        this.").append(f.field).append(" = ").append(f.field).append(";").append(nl)
        sb.append("    }").append(nl).append(nl)
        sb.append("    @Override").append(nl)
        sb.append("    public ").append(rootType).append(" getRoot() { return ").append(rootField).append("; }").append(nl).append(nl)
        if (!merge) {
            sb.append("    public static ").append(className).append(" inflate(android.view.LayoutInflater inflater) {").append(nl)
            sb.append("        return inflate(inflater, null, false);").append(nl)
            sb.append("    }").append(nl).append(nl)
            sb.append("    public static ").append(className).append(" inflate(android.view.LayoutInflater inflater, android.view.ViewGroup parent, boolean attachToParent) {").append(nl)
            sb.append("        android.view.View root = inflater.inflate(com.lagradost.cloudstream3.R.layout.").append(name).append(", parent, false);").append(nl)
            sb.append("        if (attachToParent) {").append(nl)
            sb.append("            if (parent == null) throw new NullPointerException(\"parent\");").append(nl)
            sb.append("            parent.addView(root);").append(nl)
            sb.append("        }").append(nl)
            sb.append("        return bind(root);").append(nl)
            sb.append("    }").append(nl).append(nl)
        } else {
            sb.append("    public static ").append(className).append(" inflate(android.view.LayoutInflater inflater, android.view.ViewGroup parent) {").append(nl)
            sb.append("        if (parent == null) throw new NullPointerException(\"parent\");").append(nl)
            sb.append("        inflater.inflate(com.lagradost.cloudstream3.R.layout.").append(name).append(", parent, true);").append(nl)
            sb.append("        return bind(parent);").append(nl)
            sb.append("    }").append(nl).append(nl)
        }
        sb.append("    public static ").append(className).append(" bind(android.view.View rootView) {").append(nl)
        sb.append("        ").append(rootType).append(" root = (").append(rootType).append(") rootView;").append(nl)
        fields.forEachIndexed { i, f ->
            val required = f.hits == fileCount
            val expr = f.id.r()
            if (f.includeLayout != null) {
                sb.append("        android.view.View w").append(i).append(" = root.findViewById(").append(expr).append(");").append(nl)
                if (required) {
                    sb.append("        if (w").append(i).append(" == null) throw new NullPointerException(\"Missing required view with ID: \" + root.getResources().getResourceName(").append(expr).append("));").append(nl)
                    sb.append("        ").append(f.type).append(" f").append(i).append(" = ").append(f.type).append(".bind(w").append(i).append(");").append(nl)
                } else {
                    sb.append("        ").append(f.type).append(" f").append(i).append(" = w").append(i).append(" == null ? null : ").append(f.type).append(".bind(w").append(i).append(");").append(nl)
                }
            } else if (!merge && rootIds[name] == f.id.key) {
                sb.append("        ").append(f.type).append(" f").append(i).append(" = (").append(f.type).append(") rootView;").append(nl)
            } else if (required) {
                sb.append("        ").append(f.type).append(" f").append(i).append(" = (").append(f.type).append(") root.findViewById(").append(expr).append(");").append(nl)
                sb.append("        if (f").append(i).append(" == null) throw new NullPointerException(\"Missing required view with ID: \" + root.getResources().getResourceName(").append(expr).append("));").append(nl)
            } else {
                sb.append("        ").append(f.type).append(" f").append(i).append(" = (").append(f.type).append(") root.findViewById(").append(expr).append(");").append(nl)
            }
        }
        sb.append("        return new ").append(className).append("(root")
        for (i in fields.indices) sb.append(", f").append(i)
        sb.append(");").append(nl)
        sb.append("    }").append(nl)
        sb.append("}").append(nl)
        return sb.toString()
    }
}

val generateViewBindings = tasks.register<GenerateViewBindings>("generateViewBindings") {
    resDir.set(layout.projectDirectory.dir("src/main/android-res"))
    outputDir.set(layout.buildDirectory.dir("generated/viewBinding"))
}

sourceSets {
    main {
        kotlin.srcDir(generateAndroidR.map { it.sourceOut })
        kotlin.srcDir(generatePropertyShims.map { it.outputDir })
        java.srcDir(generateBuildConfig.map { it.out })
        java.srcDir(generateViewBindings.map { it.outputDir })
        resources.srcDir(generateAndroidR.map { it.resourceOut })
    }
}

tasks.named("compileKotlin") { dependsOn(generatePropertyShims, generateViewBindings) }
tasks.named("compileJava") { dependsOn(generateViewBindings) }

tasks.named("processResources") { dependsOn(generateAndroidR) }

dependencies {
    implementation(project(":android"))
    implementation(project(":library"))
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs) {
        exclude(group = "org.jetbrains.compose.material", module = "material")
    }
    implementation(libs.bundles.compose)
    implementation(libs.kotlinx.coroutines.swing)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.network.okhttp)
    implementation(libs.dex.translator)
    implementation(libs.dex.tools)
    implementation(libs.bouncycastle)
    implementation(libs.gson)
    implementation(libs.fuzzywuzzy)
    implementation(libs.juniversalchardet)
    implementation(libs.jna)
    implementation(libs.jna.platform)
    implementation(libs.qrcode.kotlin)
    implementation(libs.anime.db)
    implementation(libs.conscrypt)

    testImplementation(libs.kotlin.test)
    testImplementation(compose.desktop.uiTestJUnit4)
}

compose.desktop {
    application {
        mainClass = "com.lagradost.desktop.MainKt"
        jvmArgs += listOf(
            "--enable-native-access=ALL-UNNAMED",
            // lets the extension sandbox install its SecurityManager (PluginSandbox); nothing else uses it
            "-Djava.security.manager=allow",
            "--add-opens=java.base/java.lang=ALL-UNNAMED",
            "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
            "--add-opens=java.desktop/java.awt=ALL-UNNAMED",
            "--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
            "--add-exports=java.desktop/sun.java2d=ALL-UNNAMED",
            "-Xss1m",
            // Java2D's own Direct3D 9 pipeline is not needed (Skia draws the window) and starting it can make the whole screen flicker on an old graphics driver
            "-Dsun.java2d.d3d=false",
            // Most window code runs in short bursts. Keep one quick compiler for the UI JVM
            // so optimizing cold screens doesn't compete with input. Workers launch separately.
            "-XX:TieredStopAtLevel=1",
            "-XX:CICompilerCount=1",
            "-XX:ReservedCodeCacheSize=128m",
            // Shenandoah: the heap is collected while the app runs, the UI thread is stopped for well under a millisecond. G1 with the tight heap it
            // had (Min/MaxHeapFreeRatio 10/30, a collection every 30 s) ran a marking cycle every few seconds while browsing, each ending in a
            // 5-21 ms stop: a dropped frame on a 144 Hz screen (6.9 ms a frame). Same browsing tour, two runs each (2026-11-11): G1 81-104 stops,
            // 18 over 5 ms, longest 15-21 ms; Shenandoah 36 stops, longest 0.3 ms, about the same CPU, 100-150 MB less memory (private 681-698 MB
            // against 826-841 after a minute idle). It returns unused heap to Windows by itself (after 5 idle minutes).
            "-XX:+UseShenandoahGC",
            "-XX:+UseStringDeduplication",
            // Cap host max heap and metaspace so Shenandoah's 5% evac reserve stays bounded (<=153 MB) on 16-64 GB PCs
            // while still leaving room for High Performance mode's 2 GB soft target.
            "-Xms64m",
            "-Xmx3g",
            "-XX:MaxMetaspaceSize=384m",
            // without a target the collector lets garbage pile up towards the heap's limit (a quarter of the PC's memory) before it runs: measured
            // 2.7 GB taken from Windows 70 s after a video that failed to load, with under 100 MB really in use. With the target it collects
            // earlier (same case: 605 MB at most); the heap may still grow past it when the app really needs more. 512 MB, not 768 (2026-11-22): the
            // live data after a minute on Home was about 60 MB, the heap had grown to 603 MB of mostly garbage
            "-XX:SoftMaxHeapSize=512m",
            // Return unused heap pages to Windows within 10 s of becoming idle (collection at least every 45 s).
            "-XX:+UnlockExperimentalVMOptions",
            // The initial 512 MiB target includes ~154 MiB of evacuation reserve. At 70%
            // the learning cycles fire on an almost empty heap, before any useful samples.
            "-XX:ShenandoahInitFreeThreshold=50",
            "-XX:ShenandoahLearningSteps=3",
            "-XX:ShenandoahUncommitDelay=10000",
            "-XX:ShenandoahGuaranteedGCInterval=45000",
            // a library that asks for a full collection (System.gc()) gets a concurrent one instead of a pause with every thread stopped
            "-XX:+ExplicitGCInvokesConcurrent",
            // start-up: the app's classes (about 12k) are loaded from a class-data-sharing archive that portableDist creates
            // (and that the JVM re-creates by itself at exit when the jars changed); the native splash shows at once
            "-XX:+AutoCreateSharedArchive",
            // forward slashes: jpackage drops backslashes from java options
            "-XX:SharedArchiveFile=\$APPDIR/cloudstream.jsa",
            "-splash:\$APPDIR/splash.png",
        )
        nativeDistributions {
            // native files the app loads straight from the install folder (app/resources): libmpv and the WebView2 loader
            appResourcesRootDir.set(project.layout.projectDirectory.dir("native"))
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Dmg)
            packageName = "CloudStream"
            packageVersion = desktopNumericVersion
            description = "CloudStream for desktop"
            vendor = "CloudStream Desktop"
            modules("java.sql", "java.naming", "jdk.unsupported", "jdk.crypto.ec", "java.management", "jdk.management", "java.net.http", "jdk.accessibility", "jdk.httpserver", "jdk.localedata", "jdk.charsets")
            // Windows certificate store (TrustStore reads it); the module exists only in a Windows JDK
            if (System.getProperty("os.name").lowercase().contains("win")) modules("jdk.crypto.mscapi")
            windows {
                iconFile.set(project.file("src/main/icons/icon.ico"))
                menuGroup = "CloudStream"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "8f7a1c2e-8d5a-4b1e-9f0e-6f1c9d3a2b7c"
            }
            linux {
                iconFile.set(project.file("src/main/icons/icon.png"))
            }
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.security.manager=allow")
}

// Synthetic in-repo Kotlin plugins compiled into deterministic .cs3 archives during test builds (zero checked-in binaries)
val offlineFixturesSourceSet = sourceSets.create("offlineFixtures") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += output + compileClasspath
}

val offlineFixturesDir = layout.buildDirectory.dir("offline-cs3-fixtures")

val buildOfflineCs3Fixtures = tasks.register("buildOfflineCs3Fixtures") {
    group = "verification"
    description = "Compiles synthetic in-repo Kotlin test plugins into offline .cs3 fixtures"
    dependsOn("compileOfflineFixturesKotlin")
    val classesDirs = offlineFixturesSourceSet.output.classesDirs
    inputs.files(classesDirs)
    outputs.dir(offlineFixturesDir)
    doLast {
        val outDir = offlineFixturesDir.get().asFile.apply {
            deleteRecursively()
            mkdirs()
        }
        val specs = listOf(
            Triple("SyntheticFullPlugin", "com/lagradost/desktop/fixtures/full/", "com.lagradost.desktop.fixtures.full.SyntheticFullPlugin"),
            Triple("SyntheticBasePlugin", "com/lagradost/desktop/fixtures/base/", "com.lagradost.desktop.fixtures.base.SyntheticBasePlugin"),
            Triple("SyntheticNoSettingsPlugin", "com/lagradost/desktop/fixtures/nosettings/", "com.lagradost.desktop.fixtures.nosettings.SyntheticNoSettingsPlugin"),
        )
        for ((name, pkgPrefix, className) in specs) {
            val cs3 = File(outDir, "$name.cs3")
            ZipOutputStream(cs3.outputStream().buffered()).use { zos ->
                val manifest = """{"name":"$name","pluginClassName":"$className","requiresResources":false,"version":1}"""
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(manifest.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                for (root in classesDirs.files) {
                    if (!root.isDirectory) continue
                    root.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
                        val rel = f.relativeTo(root).invariantSeparatorsPath
                        if (rel.startsWith(pkgPrefix)) {
                            zos.putNextEntry(ZipEntry(rel))
                            zos.write(f.readBytes())
                            zos.closeEntry()
                        }
                    }
                }
            }
        }
    }
}

// PluginSandboxTest installs the extension sandbox's SecurityManager in the test JVM (see PluginSandbox)
tasks.withType<Test>().configureEach {
    dependsOn(buildOfflineCs3Fixtures)
    jvmArgs("-Djava.security.manager=allow")
    systemProperty("cloudstream.offline.fixtures.dir", offlineFixturesDir.get().asFile.absolutePath)
    systemProperty("cloudstream.android.res.dir", layout.projectDirectory.dir("src/main/android-res").asFile.absolutePath)
    systemProperty("cloudstream.android.generated.res.dir", layout.buildDirectory.dir("generated/androidR/resources/android-res").get().asFile.absolutePath)
    doFirst {
        systemProperty("cloudstream.android.library.aars", androidLibraryRes.files.joinToString(File.pathSeparator) { it.absolutePath })
        if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            val workerClasspath = temporaryDir.resolve("appcontainer-classpath.txt")
            workerClasspath.writeText(classpath.asPath)
            systemProperty("cloudstream.worker.classpathFile", workerClasspath.absolutePath)
        }
    }
}

tasks.register<Test>("offlineParityTest") {
    group = "verification"
    description = "Runs the deterministic offline .cs3 extension parity gate (Plugin/BasePlugin, AppContainer IPC, WebView, VideoProxyRouter, headless MpvPlayer)"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    dependsOn(buildOfflineCs3Fixtures)
    filter {
        includeTestsMatching("com.lagradost.desktop.tools.OfflineCs3ParityTest")
        includeTestsMatching("com.lagradost.desktop.tools.ExtensionHarnessReportingTest")
    }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}

/**
 * The Java runtime of the app image in [root] linked again with its modules compressed (jlink zip-6): the `modules` file goes from about
 * 87 MB to about 40 MB on disk. Classes the app uses at start come from the class-data-sharing archive, so start-up does not notice.
 * Failures keep the uncompressed runtime.
 */
fun compressRuntime(root: File) {
    runCatching {
        val runtime = File(root, "runtime")
        val modules = File(runtime, "release").readLines().first { it.startsWith("MODULES=") }
            .substringAfter('=').trim('"').split(' ').filter { it.isNotBlank() }
        val jlink = File(System.getProperty("java.home"), "bin/jlink.exe")
        val out = File(root, "runtime-compressed").also { it.deleteRecursively() }
        val proc = ProcessBuilder(
            jlink.absolutePath, "--add-modules", modules.joinToString(","), "--strip-debug", "--no-header-files", "--no-man-pages",
            // (the native commands stay: the extension sandbox starts its own Java process from runtime/bin/javaw.exe, 50 KB)
            "--compress=zip-6", "--output", out.absolutePath,
        ).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        if (proc.waitFor() != 0 || !File(out, "bin/server/jvm.dll").isFile) error("jlink failed: $log")
        runtime.deleteRecursively()
        if (!out.renameTo(runtime)) error("could not replace the runtime")
        println("runtime: modules compressed (${File(runtime, "lib/modules").length() / 1_048_576} MB)")
    }.onFailure { println("runtime: left uncompressed: $it") }
}

/**
 * Start-up speed of a copy of the app image in [root]: a class-data-sharing archive of the runtime and of the app (see the notes in the body).
 * Failures only cost speed.
 */
fun trainStartupArchive(root: File) {
    // Start-up speed. jpackage's runtime has no class-data-sharing archive (JDK classes then load about twice as slowly),
    // so one is made with the JDK the runtime was linked from (its java.exe is only borrowed for this and removed again).
    // Then the app is started once on a throw-away data folder, shown every screen, and quit: the JVM writes
    // app/cloudstream.jsa at exit, which the launcher uses from then on (see jvmArgs above). Failures only cost speed.
    runCatching {
        val runtimeBin = File(root, "runtime/bin")
        val borrowed = File(runtimeBin, "java.exe")
        File(System.getProperty("java.home"), "bin/java.exe").copyTo(borrowed, overwrite = true)
        try {
            ProcessBuilder(
                borrowed.absolutePath,
                "-XX:+UseShenandoahGC",
                "-Xmx3g",
                "-XX:MaxMetaspaceSize=384m",
                "-Xshare:dump",
            ).redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor()
        } finally {
            borrowed.delete()
        }
        File(root, "app/cloudstream.jsa").delete()
        val scratch = File(System.getProperty("java.io.tmpdir"), "cloudstream-cds-training").also { it.deleteRecursively(); it.mkdirs() }
        val port = 8793
        val pb = ProcessBuilder(File(root, "CloudStream.exe").absolutePath).directory(root).redirectErrorStream(true)
        pb.environment()["JAVA_TOOL_OPTIONS"] = "-Dcloudstream.data=${scratch.absolutePath} -Dcloudstream.devport=$port -Dcloudstream.ipcport=52998"
        val proc = pb.start()
        Thread { runCatching { proc.inputStream.readBytes() } }.apply { isDaemon = true }.start()
        fun call(path: String): Boolean = runCatching {
            val token = runCatching { File(scratch, "devserver-$port.token").readText().trim() }.getOrDefault("")
            if (token.isEmpty()) return@runCatching false
            (URI("http://127.0.0.1:$port$path").toURL().openConnection() as HttpURLConnection).run {
                connectTimeout = 1000; readTimeout = 20000
                setRequestProperty("Authorization", "Bearer $token")
                responseCode in 200..299
            }
        }.getOrDefault(false)
        val deadline = System.currentTimeMillis() + 120_000
        while (System.currentTimeMillis() < deadline && !call("/state")) Thread.sleep(500)
        for (route in listOf("home", "search&q=test", "explore", "library", "schedule", "history", "stats", "downloads", "extensions", "home")) {
            call("/nav?route=$route"); Thread.sleep(1200)
        }
        // a title page (Cinemeta, the Stremio catalogue every copy lists, switched on in this throw-away folder) and the player on a generated silent
        // test picture: after Home these are the most used screens, and without them their first visit after every start loaded its classes from the jars
        call("/stremio?enable=https://v3-cinemeta.strem.io/manifest.json&on=1"); Thread.sleep(1000)
        call("/open?api=Cinemeta&url=stremio://item/movie/tt1254207&name=Big%20Buck%20Bunny"); Thread.sleep(5000)
        call("/playurl?url=av://lavfi:testsrc2=size=1280x720:rate=24&name=Test"); Thread.sleep(6000)
        call("/nav?route=back"); Thread.sleep(1500)
        // every settings page (the preference screens, the subtitle style editor, the account list): their classes and lambdas go into the archive too.
        // Home in between: a settings route only changes the page when Settings is not open already
        for (page in listOf("overview", "general", "ui", "colors", "player", "sources", "account", "security", "updates", "backup", "about")) {
            call("/nav?route=home"); Thread.sleep(400)
            call("/nav?route=settings&q=$page"); Thread.sleep(1500)
        }
        call("/nav?route=home"); Thread.sleep(800)
        call("/quit")
        proc.waitFor(60, TimeUnit.SECONDS)
        scratch.deleteRecursively()
        println("start-up archive: class-data-sharing archive " + (if (File(root, "app/cloudstream.jsa").exists()) "created" else "NOT created"))
    }.onFailure { println("start-up archive: start-up archive skipped: $it") }
}

// Compose Desktop's createDistributable can stay UP-TO-DATE when only files in app/native change:
// track app/native explicitly so updated DLLs and companion NOTICE files always bundle into app/resources.
tasks.matching { it.name == "createDistributable" || it.name == "prepareAppResources" }.configureEach {
    inputs.dir(layout.projectDirectory.dir("native"))
}

// Portable build: ./gradlew :app:portableDist -> dist/CloudStream-Portable/CloudStream.exe
// Nothing to install; because of portable.txt everything the app stores goes to the data folder next to the exe.
tasks.register<Copy>("portableDist") {
    group = "distribution"
    description = "Portable app folder (no installer) in dist/CloudStream-Portable"
    dependsOn("createDistributable")
    val target = rootProject.layout.projectDirectory.dir("dist/CloudStream-Portable")
    from(layout.buildDirectory.dir("compose/binaries/main/app/CloudStream"))
    from("src/main/splash") { into("app") }
    from(rootProject.layout.projectDirectory.file("LICENSE"))
    into(target)
    doFirst {
        // an older copy must not leave stale jars behind; the data folder stays
        delete(target.dir("app"), target.dir("runtime"))
    }
    doLast {
        target.file("portable.txt").asFile.writeText(
            "CloudStream portable mode.\r\n" +
                "While this file (or a data folder) is next to CloudStream.exe, settings, extensions and caches are kept in the data folder here.\r\n" +
                "Move or copy this whole folder to take everything with you; delete it to remove everything.\r\n",
        )
        // for a window that flickers or is blank: starts the app drawing with the processor (and keeps that choice, see Graphics.choiceFromArgs)
        target.file("CloudStream (safe graphics).cmd").asFile.writeText("@echo off\r\nstart \"\" \"%~dp0CloudStream.exe\" --safe-graphics\r\n")
        compressRuntime(target.asFile)
        trainStartupArchive(target.asFile)
    }
}

// Portable zip of a release: ./gradlew :app:portableZip -> dist/release/CloudStream-<version>-windows-x64-portable.zip
// The folder of portableDist without a data folder. The in-app updater of a portable copy downloads this file (`*portable*.zip`) and unpacks
// it over `app` and `runtime`; a release should carry it next to the MSI and the setup program (tools/installer/cloudstream.iss).
tasks.register<Zip>("portableZip") {
    group = "distribution"
    description = "Portable zip of a release in dist/release (no data folder)"
    dependsOn("portableDist")
    from(rootProject.layout.projectDirectory.dir("dist/CloudStream-Portable")) { exclude("data", "data/**") }
    archiveFileName.set("CloudStream-$desktopVersion-windows-x64-portable.zip")
    destinationDirectory.set(rootProject.layout.projectDirectory.dir("dist/release"))
}

// Shared native-filesystem staging directory for Linux packages (avoids NTFS/DrvFs 0777 permission issues under WSL2)
val linuxStageRoot = File(System.getProperty("java.io.tmpdir"), "cloudstream-linux-stage")

fun runLinuxCmd(vararg cmd: String, dir: File? = null): String {
    val pb = ProcessBuilder(*cmd).redirectErrorStream(true)
    if (dir != null) pb.directory(dir)
    val proc = pb.start()
    val out = proc.inputStream.bufferedReader().readText()
    if (proc.waitFor() != 0) throw GradleException("Command failed (${cmd.joinToString(" ")}):\n$out")
    return out
}

fun compressLinuxRuntime(root: File) {
    runCatching {
        val runtime = File(root, "lib/runtime")
        val releaseFile = File(runtime, "release")
        if (!releaseFile.isFile) return
        val modules = releaseFile.readLines().first { it.startsWith("MODULES=") }
            .substringAfter('=').trim('"').split(' ').filter { it.isNotBlank() }
        val jlink = File(System.getProperty("java.home"), "bin/jlink")
        val out = File(root, "lib/runtime-compressed").also { it.deleteRecursively() }
        val proc = ProcessBuilder(
            jlink.absolutePath, "--add-modules", modules.joinToString(","), "--strip-debug", "--no-header-files", "--no-man-pages",
            "--compress=zip-6", "--output", out.absolutePath,
        ).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        if (proc.waitFor() != 0 || !File(out, "lib/server/libjvm.so").isFile) error("jlink failed: $log")
        runtime.deleteRecursively()
        if (!out.renameTo(runtime)) error("could not replace Linux runtime")
        println("linux runtime: modules compressed (${File(runtime, "lib/modules").length() / 1_048_576} MB)")
    }.onFailure { println("linux runtime: left uncompressed: $it") }
}

fun linuxDesktopEntry(execLine: String, iconName: String, extraLines: String = ""): String = buildString {
    append("[Desktop Entry]\n")
    append("Type=Application\n")
    append("Name=CloudStream\n")
    append("Comment=Watch movies, series, anime and live TV through extensions\n")
    append("Exec=").append(execLine).append("\n")
    append("Icon=").append(iconName).append("\n")
    append("Terminal=false\n")
    append("Categories=AudioVideo;Video;Player;\n")
    append("MimeType=x-scheme-handler/cloudstreamrepo;x-scheme-handler/cloudstreamapp;x-scheme-handler/cloudstreamsearch;x-scheme-handler/csshare;\n")
    append("StartupWMClass=CloudStream\n")
    if (extraLines.isNotEmpty()) append(extraLines)
}

fun fixLinuxImagePermissions(root: File) {
    runLinuxCmd("chmod", "-R", "u=rwX,go=rX", root.absolutePath)
    File(root, "bin").listFiles()?.forEach { if (it.isFile) it.setExecutable(true, false) }
    File(root, "lib/runtime/bin").listFiles()?.forEach { if (it.isFile) it.setExecutable(true, false) }
    File(root, "lib/runtime/lib/jspawnhelper").takeIf { it.isFile }?.setExecutable(true, false)
    File(root, "install-desktop-entry.sh").takeIf { it.isFile }?.setExecutable(true, false)
}

// Staged Linux app image (on native Linux tmpdir for clean POSIX permissions even under WSL2):
// ./gradlew :app:linuxImage
tasks.register("linuxImage") {
    group = "distribution"
    description = "Staged Linux app image with compressed JRE runtime"
    dependsOn("createDistributable")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val distDir = layout.buildDirectory.dir("compose/binaries/main/app/CloudStream")
    val splashDir = layout.projectDirectory.dir("src/main/splash")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    val readme = rootProject.layout.projectDirectory.file("tools/linux/README-LINUX.txt")
    val desktopScript = rootProject.layout.projectDirectory.file("tools/linux/install-desktop-entry.sh")
    doLast {
        val stage = File(linuxStageRoot, "image").also { it.deleteRecursively(); it.mkdirs() }
        val root = File(stage, "CloudStream")
        runLinuxCmd("cp", "-a", distDir.get().asFile.absolutePath, root.absolutePath)
        val appDir = File(root, "lib/app").apply { mkdirs() }
        splashDir.asFile.listFiles()?.forEach { f ->
            if (f.isFile) f.copyTo(File(appDir, f.name), overwrite = true)
        }
        license.asFile.copyTo(File(root, "LICENSE"), overwrite = true)
        File(root, "README-LINUX.txt").writeText(readme.asFile.readText().replace("\r\n", "\n"))
        File(root, "install-desktop-entry.sh").writeText(desktopScript.asFile.readText().replace("\r\n", "\n"))
        compressLinuxRuntime(root)
        fixLinuxImagePermissions(root)
        println("linuxImage: ${root.absolutePath}")
    }
}

// Experimental Linux portable tarball: ./gradlew :app:linuxTar -> dist/release/CloudStream-<version>-linux-x64.tar.gz
tasks.register("linuxTar") {
    group = "distribution"
    description = "Linux portable app folder as a tar.gz in dist/release"
    dependsOn("linuxImage")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val version = desktopVersion
    doLast {
        val outDir = dest.asFile.apply { mkdirs() }
        val outFile = File(outDir, "CloudStream-$version-linux-x64.tar.gz")
        val imageParent = File(linuxStageRoot, "image")
        runLinuxCmd("tar", "--owner=0", "--group=0", "-czf", outFile.absolutePath, "-C", imageParent.absolutePath, "CloudStream")
        println("linuxTar: ${outFile.absolutePath} (${outFile.length() / 1_048_576} MB)")
    }
}

// Debian/Ubuntu package: ./gradlew :app:linuxDeb -> dist/release/CloudStream-<version>-linux-x64.deb
tasks.register("linuxDeb") {
    group = "distribution"
    description = "Debian/Ubuntu .deb package in dist/release"
    dependsOn("linuxImage")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val icon = layout.projectDirectory.file("src/main/icons/icon.png")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    val version = desktopVersion
    doLast {
        val image = File(linuxStageRoot, "image/CloudStream")
        val stage = File(linuxStageRoot, "deb").also { it.deleteRecursively(); it.mkdirs() }
        try {
            val optTarget = File(stage, "opt/cloudstream").apply { parentFile.mkdirs() }
            runLinuxCmd("cp", "-a", image.absolutePath, optTarget.absolutePath)
            val usrBin = File(stage, "usr/bin").apply { mkdirs() }
            runLinuxCmd("ln", "-s", "/opt/cloudstream/bin/CloudStream", File(usrBin, "cloudstream").absolutePath)
            val appsDir = File(stage, "usr/share/applications").apply { mkdirs() }
            File(appsDir, "cloudstream.desktop").writeText(
                linuxDesktopEntry("/opt/cloudstream/bin/CloudStream %u", "cloudstream"),
            )
            for (iconDir in listOf("usr/share/icons/hicolor/256x256/apps", "usr/share/pixmaps")) {
                val targetIcon = File(stage, "$iconDir/cloudstream.png").apply { parentFile.mkdirs() }
                icon.asFile.copyTo(targetIcon, overwrite = true)
            }
            val docDir = File(stage, "usr/share/doc/cloudstream").apply { mkdirs() }
            license.asFile.copyTo(File(docDir, "copyright"), overwrite = true)

            val installedKb = runLinuxCmd("du", "-sk", File(stage, "opt").absolutePath).trim().substringBefore('\t').toLongOrNull() ?: 250_000L
            val debVer = version.replace("-", "~")
            val debianDir = File(stage, "DEBIAN").apply { mkdirs() }
            File(debianDir, "control").writeText(
                """
                Package: cloudstream
                Version: $debVer
                Section: video
                Priority: optional
                Architecture: amd64
                Installed-Size: $installedKb
                Maintainer: CloudStream Desktop <https://github.com/lelouchcodes11/cs3d>
                Homepage: https://github.com/lelouchcodes11/cs3d
                Depends: libmpv2 | libmpv1, libc6, libx11-6, libxext6, libxrender1, libxtst6, libxi6, libfreetype6, fontconfig
                Recommends: mpv, xdg-utils
                Description: CloudStream for Linux (experimental)
                 Movies, series, anime and live TV desktop app with an mpv player
                 and support for CloudStream extensions, Stremio add-ons and IPTV.
                """.trimIndent() + "\n",
            )
            val hookScript = """
                #!/bin/sh
                set -e
                command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
                command -v gtk-update-icon-cache >/dev/null 2>&1 && gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor >/dev/null 2>&1 || true
                exit 0
            """.trimIndent() + "\n"
            for (name in listOf("postinst", "postrm")) {
                File(debianDir, name).apply { writeText(hookScript); setExecutable(true, false) }
            }
            runLinuxCmd("chmod", "0755", debianDir.absolutePath)
            val outDir = dest.asFile.apply { mkdirs() }
            val outDeb = File(outDir, "CloudStream-$version-linux-x64.deb")
            outDeb.delete()
            val buildRes = runCatching {
                runLinuxCmd("dpkg-deb", "--root-owner-group", "--build", stage.absolutePath, outDeb.absolutePath)
            }
            if (buildRes.isFailure) {
                runLinuxCmd("fakeroot", "dpkg-deb", "--build", stage.absolutePath, outDeb.absolutePath)
            }
            println("linuxDeb: ${outDeb.absolutePath} (${outDeb.length() / 1_048_576} MB)")
        } finally {
            stage.deleteRecursively()
        }
    }
}

// Universal Linux AppImage: ./gradlew :app:linuxAppImage -> dist/release/CloudStream-<version>-linux-x64.AppImage
tasks.register("linuxAppImage") {
    group = "distribution"
    description = "Universal Linux .AppImage in dist/release"
    dependsOn("linuxImage")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val icon = layout.projectDirectory.file("src/main/icons/icon.png")
    val toolsDir = layout.buildDirectory.dir("linux-tools")
    val version = desktopVersion
    doLast {
        val image = File(linuxStageRoot, "image/CloudStream")
        val runtimeFile = File(toolsDir.get().asFile.apply { mkdirs() }, "runtime-x86_64")
        val validRuntime = runtimeFile.isFile && runtimeFile.length() > 65_536 &&
            runtimeFile.inputStream().use { s ->
                val b = ByteArray(4)
                s.read(b) == 4 && b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() && b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
            }
        if (!validRuntime) {
            val url = "https://github.com/AppImage/type2-runtime/releases/download/continuous/runtime-x86_64"
            val tmp = File(runtimeFile.parentFile, "runtime-x86_64.tmp")
            runLinuxCmd("curl", "-fSL", "--retry", "3", "-o", tmp.absolutePath, url)
            val magic = tmp.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
            if (tmp.length() <= 65_536 || magic[0] != 0x7f.toByte() || magic[1] != 'E'.code.toByte()) {
                tmp.delete()
                throw GradleException("Downloaded AppImage runtime is invalid")
            }
            tmp.renameTo(runtimeFile)
        }
        val stage = File(linuxStageRoot, "appimage").also { it.deleteRecursively(); it.mkdirs() }
        try {
            val appDir = File(stage, "CloudStream.AppDir").apply { mkdirs() }
            val optTarget = File(appDir, "usr/opt/cloudstream").apply { parentFile.mkdirs() }
            runLinuxCmd("cp", "-a", image.absolutePath, optTarget.absolutePath)
            val appRun = File(appDir, "AppRun")
            val dl = "$"
            appRun.writeText(
                """
                #!/bin/sh
                set -e
                HERE="${dl}(dirname "${dl}(readlink -f "${dl}0")")"
                exec "${dl}HERE/usr/opt/cloudstream/bin/CloudStream" "${dl}@"
                """.trimIndent() + "\n",
            )
            appRun.setExecutable(true, false)
            val desktop = linuxDesktopEntry("AppRun %u", "cloudstream", "X-AppImage-Version=$version\n")
            File(appDir, "cloudstream.desktop").writeText(desktop)
            val shareApps = File(appDir, "usr/share/applications").apply { mkdirs() }
            File(shareApps, "cloudstream.desktop").writeText(desktop)
            icon.asFile.copyTo(File(appDir, "cloudstream.png"), overwrite = true)
            icon.asFile.copyTo(File(appDir, ".DirIcon"), overwrite = true)
            val shareIcon = File(appDir, "usr/share/icons/hicolor/256x256/apps/cloudstream.png").apply { parentFile.mkdirs() }
            icon.asFile.copyTo(shareIcon, overwrite = true)

            val squash = File(stage, "cloudstream.squashfs")
            runLinuxCmd("mksquashfs", appDir.absolutePath, squash.absolutePath, "-root-owned", "-noappend", "-comp", "gzip", "-b", "1M")

            val outDir = dest.asFile.apply { mkdirs() }
            val outFile = File(outDir, "CloudStream-$version-linux-x64.AppImage")
            BufferedOutputStream(outFile.outputStream()).use { out ->
                runtimeFile.inputStream().use { it.copyTo(out) }
                squash.inputStream().use { it.copyTo(out) }
            }
            outFile.setExecutable(true, false)
            println("linuxAppImage: ${outFile.absolutePath} (${outFile.length() / 1_048_576} MB)")
        } finally {
            stage.deleteRecursively()
        }
    }
}

// Arch Linux / Manjaro / CachyOS package: ./gradlew :app:linuxArch -> dist/release/CloudStream-<version>-linux-x64.pkg.tar.xz
tasks.register("linuxArch") {
    group = "distribution"
    description = "Arch Linux .pkg.tar.xz package in dist/release"
    dependsOn("linuxImage")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val icon = layout.projectDirectory.file("src/main/icons/icon.png")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    val version = desktopVersion
    doLast {
        val image = File(linuxStageRoot, "image/CloudStream")
        val stage = File(linuxStageRoot, "arch").also { it.deleteRecursively(); it.mkdirs() }
        try {
            val optTarget = File(stage, "opt/cloudstream").apply { parentFile.mkdirs() }
            runLinuxCmd("cp", "-a", image.absolutePath, optTarget.absolutePath)
            val usrBin = File(stage, "usr/bin").apply { mkdirs() }
            runLinuxCmd("ln", "-s", "/opt/cloudstream/bin/CloudStream", File(usrBin, "cloudstream").absolutePath)
            val appsDir = File(stage, "usr/share/applications").apply { mkdirs() }
            File(appsDir, "cloudstream.desktop").writeText(
                linuxDesktopEntry("/opt/cloudstream/bin/CloudStream %u", "cloudstream"),
            )
            val iconTarget = File(stage, "usr/share/icons/hicolor/256x256/apps/cloudstream.png").apply { parentFile.mkdirs() }
            icon.asFile.copyTo(iconTarget, overwrite = true)
            val licTarget = File(stage, "usr/share/licenses/cloudstream/LICENSE").apply { parentFile.mkdirs() }
            license.asFile.copyTo(licTarget, overwrite = true)

            val sizeBytes = runLinuxCmd("du", "-sb", File(stage, "opt").absolutePath).trim().substringBefore('\t').toLongOrNull() ?: 260_000_000L
            val archVer = version.replace("-", "_")
            val buildDate = System.currentTimeMillis() / 1000L
            File(stage, ".PKGINFO").writeText(
                """
                # Generated by CloudStreamDesktop Gradle build
                pkgname = cloudstream
                pkgbase = cloudstream
                pkgver = $archVer-1
                pkgdesc = Movies, series, anime and live TV desktop app with an mpv player (experimental Linux build)
                url = https://github.com/lelouchcodes11/cs3d
                builddate = $buildDate
                packager = CloudStream Desktop <https://github.com/lelouchcodes11/cs3d>
                size = $sizeBytes
                arch = x86_64
                license = GPL-3.0-or-later
                depend = mpv
                depend = hicolor-icon-theme
                depend = desktop-file-utils
                optdepend = xdg-utils: open external links and folders
                """.trimIndent() + "\n",
            )
            File(stage, ".INSTALL").writeText(
                """
                post_install() {
                  command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
                  command -v gtk-update-icon-cache >/dev/null 2>&1 && gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor >/dev/null 2>&1 || true
                }
                post_upgrade() {
                  post_install
                }
                post_remove() {
                  post_install
                }
                """.trimIndent() + "\n",
            )
            val outDir = dest.asFile.apply { mkdirs() }
            val outPkg = File(outDir, "CloudStream-$version-linux-x64.pkg.tar.xz")
            outPkg.delete()
            runLinuxCmd("tar", "--owner=0", "--group=0", "-cJf", outPkg.absolutePath, "-C", stage.absolutePath, ".PKGINFO", ".INSTALL", "opt", "usr")
            println("linuxArch: ${outPkg.absolutePath} (${outPkg.length() / 1_048_576} MB)")
        } finally {
            stage.deleteRecursively()
        }
    }
}

// Fedora/RHEL/openSUSE package: ./gradlew :app:linuxRpm -> dist/release/CloudStream-<version>-linux-x64.rpm
tasks.register("linuxRpm") {
    group = "distribution"
    description = "Fedora/RHEL/openSUSE .rpm package in dist/release (requires rpmbuild)"
    dependsOn("linuxImage")
    onlyIf { !System.getProperty("os.name").lowercase().contains("win") }
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val icon = layout.projectDirectory.file("src/main/icons/icon.png")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    val version = desktopVersion
    val numericVersion = desktopNumericVersion
    val requireRpm = (project.findProperty("requireRpm") as String?)?.equals("true", ignoreCase = true) == true
    doLast {
        val hasRpmbuild = runCatching { runLinuxCmd("sh", "-c", "command -v rpmbuild") }.isSuccess
        if (!hasRpmbuild) {
            val msg = "linuxRpm: skipped (rpmbuild not found on PATH; install the 'rpm' package or run in CI)"
            if (requireRpm) throw GradleException(msg) else {
                println(msg)
                return@doLast
            }
        }
        val image = File(linuxStageRoot, "image/CloudStream")
        val topDir = File(linuxStageRoot, "rpmbuild").also { it.deleteRecursively(); it.mkdirs() }
        try {
            for (sub in listOf("BUILD", "RPMS", "SOURCES", "SPECS", "SRPMS")) File(topDir, sub).mkdirs()
            val rpmRelease = if (version.contains('-')) "0.1." + version.substringAfter('-').replace('-', '.') else "1"
            val desktopFile = File(topDir, "SOURCES/cloudstream.desktop").apply {
                writeText(linuxDesktopEntry("/opt/cloudstream/bin/CloudStream %u", "cloudstream"))
            }
            val spec = File(topDir, "SPECS/cloudstream.spec")
            spec.writeText(
                """
                %global debug_package %{nil}
                %define _build_id_links none
                %define __brp_strip %{nil}
                %define __brp_strip_comment_note %{nil}
                %define __brp_strip_static_archive %{nil}
                %define __os_install_post %{nil}

                Name:           cloudstream
                Version:        $numericVersion
                Release:        $rpmRelease
                Summary:        CloudStream for Linux (experimental)
                License:        GPL-3.0-or-later
                URL:            https://github.com/lelouchcodes11/cs3d
                AutoReqProv:    no
                Requires:       (mpv-libs or libmpv2 or libmpv1 or mpv)

                %description
                Movies, series, anime and live TV desktop app with an mpv player
                and support for CloudStream extensions, Stremio add-ons and IPTV.

                %install
                mkdir -p %{buildroot}/opt/cloudstream
                cp -a "${image.absolutePath}/." %{buildroot}/opt/cloudstream/
                mkdir -p %{buildroot}/usr/bin
                ln -s /opt/cloudstream/bin/CloudStream %{buildroot}/usr/bin/cloudstream
                mkdir -p %{buildroot}/usr/share/applications
                install -m 0644 "${desktopFile.absolutePath}" %{buildroot}/usr/share/applications/cloudstream.desktop
                mkdir -p %{buildroot}/usr/share/icons/hicolor/256x256/apps
                install -m 0644 "${icon.asFile.absolutePath}" %{buildroot}/usr/share/icons/hicolor/256x256/apps/cloudstream.png
                mkdir -p %{buildroot}/usr/share/licenses/cloudstream
                install -m 0644 "${license.asFile.absolutePath}" %{buildroot}/usr/share/licenses/cloudstream/LICENSE

                %post
                command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
                command -v gtk-update-icon-cache >/dev/null 2>&1 && gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor >/dev/null 2>&1 || true
                exit 0

                %postun
                command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
                command -v gtk-update-icon-cache >/dev/null 2>&1 && gtk-update-icon-cache -q -t -f /usr/share/icons/hicolor >/dev/null 2>&1 || true
                exit 0

                %files
                /opt/cloudstream
                /usr/bin/cloudstream
                /usr/share/applications/cloudstream.desktop
                /usr/share/icons/hicolor/256x256/apps/cloudstream.png
                %license /usr/share/licenses/cloudstream/LICENSE
                """.trimIndent() + "\n",
            )
            runLinuxCmd("rpmbuild", "--define", "_topdir ${topDir.absolutePath}", "-bb", spec.absolutePath)
            val builtRpm = File(topDir, "RPMS").walkTopDown().firstOrNull { it.isFile && it.extension == "rpm" }
                ?: throw GradleException("rpmbuild finished but no .rpm file was found under ${topDir.absolutePath}/RPMS")
            val outDir = dest.asFile.apply { mkdirs() }
            val outRpm = File(outDir, "CloudStream-$version-linux-x64.rpm")
            builtRpm.copyTo(outRpm, overwrite = true)
            println("linuxRpm: ${outRpm.absolutePath} (${outRpm.length() / 1_048_576} MB)")
        } finally {
            topDir.deleteRecursively()
        }
    }
}

// All Linux release formats in one task: .tar.gz, .deb, .AppImage, .pkg.tar.xz, and .rpm
tasks.register("linuxPackages") {
    group = "distribution"
    description = "Builds all Linux release formats (.tar.gz, .deb, .AppImage, .pkg.tar.xz, .rpm) in dist/release"
    dependsOn("linuxTar", "linuxDeb", "linuxAppImage", "linuxArch", "linuxRpm")
}

// Staged installer app image: ./gradlew :app:installerImage -> app/build/installer/CloudStream
// The compressed, CDS-trained app image (without portable.txt) shared by both Inno Setup (-setup.exe) and installerMsi (.msi).
tasks.register("installerImage") {
    group = "distribution"
    description = "Staged Windows installer app image in app/build/installer/CloudStream"
    dependsOn("createDistributable")
    val image = layout.buildDirectory.dir("compose/binaries/main/app/CloudStream")
    val staging = layout.buildDirectory.dir("installer")
    val splash = layout.projectDirectory.dir("src/main/splash")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    doLast {
        val stage = staging.get().asFile.also { it.deleteRecursively(); it.mkdirs() }
        val root = File(stage, "CloudStream")
        image.get().asFile.copyRecursively(root, overwrite = true)
        splash.asFile.copyRecursively(File(root, "app"), overwrite = true)
        license.asFile.copyTo(File(root, "LICENSE"), overwrite = true)
        compressRuntime(root)
        trainStartupArchive(root)
        println("installerImage: ${root.absolutePath}")
    }
}

// Installer: ./gradlew :app:installerMsi -> dist/release/CloudStream-<version>-windows-x64.msi
// One MSI for the current user (no administrator rights; start menu entry, desktop shortcut, folder of choice, default %LOCALAPPDATA%\CloudStream).
// A newer MSI of the same product (same upgrade UUID) replaces the installed version, which is how the app's update checker installs a release.
// The data of an installed copy lives in %APPDATA%\CloudStream (a portable copy keeps it next to the exe). jpackage needs the WiX Toolset 3.x
// (candle.exe, light.exe) on PATH; the windows runners of GitHub Actions have it.
tasks.register("installerMsi") {
    group = "distribution"
    description = "Windows installer (MSI) in dist/release"
    dependsOn("installerImage")
    val staging = layout.buildDirectory.dir("installer")
    val icon = layout.projectDirectory.file("src/main/icons/icon.ico")
    val license = rootProject.layout.projectDirectory.file("LICENSE")
    val dest = rootProject.layout.projectDirectory.dir("dist/release")
    val version = desktopVersion
    val numericVersion = desktopNumericVersion
    doLast {
        val stage = staging.get().asFile
        val root = File(stage, "CloudStream")
        val jpackage = File(System.getProperty("java.home"), "bin/jpackage.exe")
        val command = listOf(
            jpackage.absolutePath, "--type", "msi", "--app-image", root.absolutePath, "--dest", stage.absolutePath,
            "--name", "CloudStream", "--app-version", numericVersion, "--vendor", "CloudStream Desktop", "--description", "CloudStream for desktop",
            "--license-file", license.asFile.absolutePath,
            "--icon", icon.asFile.absolutePath, "--win-per-user-install", "--win-menu", "--win-menu-group", "CloudStream",
            "--win-shortcut", "--win-dir-chooser", "--win-upgrade-uuid", "8f7a1c2e-8d5a-4b1e-9f0e-6f1c9d3a2b7c",
        )
        val proc = ProcessBuilder(command).directory(stage).redirectErrorStream(true).start()
        val log = proc.inputStream.bufferedReader().readText()
        if (proc.waitFor() != 0) throw GradleException("jpackage failed (is the WiX Toolset 3.x on PATH?):\n$log")
        val built = File(stage, "CloudStream-$numericVersion.msi")
        // jpackage's installer deletes the whole install folder when an older version is removed, data folder included (it wiped 826 MB of a user's
        // data on an upgrade): tools/patch-msi.ps1 makes the upgrade keep the data and stops the product from wiping its folder
        val patcher = ProcessBuilder(
            "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
            rootProject.layout.projectDirectory.file("tools/patch-msi.ps1").asFile.absolutePath, built.absolutePath,
        ).redirectErrorStream(true).start()
        val patchLog = patcher.inputStream.bufferedReader().readText()
        if (patcher.waitFor() != 0) throw GradleException("patching the MSI failed:\n$patchLog")
        println(patchLog.trim())
        val out = dest.asFile.also { it.mkdirs() }
        val msi = File(out, "CloudStream-$version-windows-x64.msi")
        built.copyTo(msi, overwrite = true)
        println("installerMsi: ${msi.absolutePath} (${msi.length() / 1_048_576} MB)")
    }
}

// Lightweight incremental code patch:
// ./gradlew :app:buildPatch -PbaseImage=<dir or previous portable.zip> -PfromVersion=1.5.0
// -> dist/release/CloudStream-<desktopVersion>-from-<fromVersion>-patch.zip (typically 1-3 MB)
tasks.register<JavaExec>("buildPatch") {
    group = "distribution"
    description = "Builds a lightweight incremental delta patch zip between a base release image and the current app image"
    dependsOn("installerImage")
    mainClass.set("com.lagradost.desktop.update.PatchEngine")
    classpath = sourceSets.main.get().runtimeClasspath
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    doFirst {
        val basePath = (project.findProperty("baseImage") as String?)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw GradleException("Pass -PbaseImage=<previous CloudStream folder or portable zip>")
        val fromVer = (project.findProperty("fromVersion") as String?)?.trim()?.trimStart('v', 'V')?.takeIf { it.isNotEmpty() }
            ?: throw GradleException("Pass -PfromVersion=<previous version, e.g. 1.5.0>")
        val targetImage = layout.buildDirectory.dir("installer/CloudStream").get().asFile
        val outDir = rootProject.layout.projectDirectory.dir("dist/release").asFile.apply { mkdirs() }
        val outZip = File(outDir, "CloudStream-$desktopVersion-from-$fromVer-patch.zip")
        args = listOf(basePath, targetImage.absolutePath, outZip.absolutePath, fromVer, desktopVersion)
    }
}

tasks.register("printRuntimeClasspath") {
    val cp = configurations.named("runtimeClasspath")
    doLast { cp.get().resolve().forEach { println("CP:" + it.absolutePath) } }
}

// Extension harness: ./gradlew :app:runHarness -Pargs="<dataDir> <repos> <load|full|audit|settings> [filters]" [-Pjvm="-Dharness.budgetSeconds=420"]
tasks.register<JavaExec>("runHarness") {
    group = "verification"
    mainClass.set("com.lagradost.desktop.tools.ExtensionHarness")
    classpath = sourceSets.main.get().runtimeClasspath
    jvmArgs("-Xmx3g", "--enable-native-access=ALL-UNNAMED", "-Djava.security.manager=allow", "-Dfile.encoding=UTF-8")
    jvmArgs((project.findProperty("jvm") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList<String>())
    args = (project.findProperty("args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

// WebViews use Edge WebView2 (part of Windows). Bundled Chromium (JCEF) is only the fallback for a PC without it: jcefmaven downloads its
// files on first use there (about 150 MB), so they are no longer part of the installer.

// Development run with a separate data folder and the local dev control server:
// ./gradlew :app:runDev -PdataDir=<dir> [-PdevPort=8765]
tasks.register<JavaExec>("runDev") {
    group = "application"
    mainClass.set("com.lagradost.desktop.MainKt")
    classpath = sourceSets.main.get().runtimeClasspath
    jvmArgs(
        "-Xms64m",
        "-Xmx3g",
        "-XX:SoftMaxHeapSize=512m",
        "-XX:MaxMetaspaceSize=384m",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:ShenandoahUncommitDelay=10000",
        "-XX:ShenandoahGuaranteedGCInterval=45000",
        "-XX:+ExplicitGCInvokesConcurrent",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt=ALL-UNNAMED",
        "--add-exports=java.desktop/sun.awt=ALL-UNNAMED",
        "--add-exports=java.desktop/sun.java2d=ALL-UNNAMED",
        "-Xss1m",
        "-XX:+UseShenandoahGC",
        "-Dfile.encoding=UTF-8",
    )
    (project.findProperty("dataDir") as String?)?.let { jvmArgs("-Dcloudstream.data=$it") }
    (project.findProperty("devPort") as String?)?.let { jvmArgs("-Dcloudstream.devport=$it") }
    args = (project.findProperty("appArgs") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
}

// Link lab: real extension links through the Exo style fetch and the desktop player.
// ./gradlew :app:runLinkLab -Pargs="<dataDir> phisher,megix streamplay,cinestream 60 Inception|Breaking Bad"
tasks.register<JavaExec>("runLinkLab") {
    group = "verification"
    mainClass.set("com.lagradost.desktop.tools.LinkLab")
    classpath = sourceSets.main.get().runtimeClasspath
    jvmArgs("-Xmx3g", "--enable-native-access=ALL-UNNAMED", "-Djava.security.manager=allow", "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8")
    jvmArgs((project.findProperty("jvm") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList<String>())
    args = (project.findProperty("args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}

// Prototype: mpv with its own GPU renderer inside a Compose SwingPanel, Compose controls above it (see tools/EmbedProto.kt)
// ./gradlew :app:runEmbedProto -Pargs="<video file or url> [screenshotDir]"
tasks.register<JavaExec>("runEmbedProto") {
    group = "verification"
    mainClass.set("com.lagradost.desktop.tools.EmbedProtoKt")
    classpath = sourceSets.main.get().runtimeClasspath
    jvmArgs("-Xmx2g", "--enable-native-access=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED", "--add-opens=java.desktop/sun.awt=ALL-UNNAMED", "--add-opens=java.desktop/java.awt=ALL-UNNAMED", "--add-exports=java.desktop/sun.awt=ALL-UNNAMED", "-Dfile.encoding=UTF-8")
    jvmArgs((project.findProperty("jvm") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList<String>())
    args = (project.findProperty("args") as String?)?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
}
