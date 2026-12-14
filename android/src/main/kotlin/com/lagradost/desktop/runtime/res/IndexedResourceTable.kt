package com.lagradost.desktop.runtime.res

import android.content.res.Configuration
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Comparator
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Resource table for the application's resources: the upstream Android res/ folder merged over the
 * Android libraries' resources (Material, AppCompat ...).
 *
 * In packaged builds, reads build-time compiled binary tables under [root]:
 * - `index.bin`: resource IDs, types, names, file paths, framework attr names, and pre-parsed folder qualifiers
 * - `<values-folder>/values.bin`: non-style values (strings, plurals, arrays, colors, dimens, ints, bools, ...)
 * - `<values-folder>/styles.bin`: styles and parent links, loaded independently on demand
 * - `attr-formats.bin`: enum/flag attribute maps from default `values/`
 *
 * When `index.bin` is absent (e.g. custom test classloaders), falls back to reading `index.txt` and
 * plain XML files under [root].
 */
class IndexedResourceTable(
    private val loader: ClassLoader,
    private val root: String = "android-res",
    private val packageName: String = "com.lagradost.cloudstream3",
) : ResourceTable {
    companion object {
        internal const val MAGIC_INDEX = 0x43535249 // "CSRI"
        internal const val MAGIC_VALUES = 0x43535256 // "CSRV"
        internal const val MAGIC_STYLES = 0x43535253 // "CSRS"
        internal const val MAGIC_ATTRS = 0x43535241 // "CSRA"
        internal const val FORMAT_VERSION = 2

        internal const val FOLDER_HAS_VALUES = 0x01
        internal const val FOLDER_HAS_STYLES = 0x02

        internal const val TAG_STRING = 1
        internal const val TAG_PLURALS = 2
        internal const val TAG_STRING_ARRAY = 3
        internal const val TAG_INT_ARRAY_REFS = 4
        internal const val TAG_INT_ARRAY = 5
        internal const val TAG_COLOR = 6
        internal const val TAG_DIMEN = 7
        internal const val TAG_INTEGER = 8
        internal const val TAG_BOOL = 9
        internal const val TAG_REF = 10
        internal const val TAG_FW_REF = 11
        internal const val TAG_ATTR = 12
        internal const val TAG_FW_ATTR = 13
        internal const val TAG_RAW_STRING_VAL = 14

        internal const val ATTR_KIND_APP = 0
        internal const val ATTR_KIND_FW = 1

        private val FOLDER_COMPARATOR = Comparator<Pair<String, Qualifiers>> { a, b ->
            val qa = a.second
            val qb = b.second
            var c = (if (qb.language != null) 1 else 0) - (if (qa.language != null) 1 else 0)
            if (c != 0) return@Comparator c
            c = (if (qb.region != null) 1 else 0) - (if (qa.region != null) 1 else 0)
            if (c != 0) return@Comparator c
            c = qb.sw - qa.sw
            if (c != 0) return@Comparator c
            c = qb.w - qa.w
            if (c != 0) return@Comparator c
            c = qb.h - qa.h
            if (c != 0) return@Comparator c
            c = (if (qb.orientation != 0) 1 else 0) - (if (qa.orientation != 0) 1 else 0)
            if (c != 0) return@Comparator c
            c = (if (qb.night != null) 1 else 0) - (if (qa.night != null) 1 else 0)
            if (c != 0) return@Comparator c
            qb.version - qa.version
        }
    }

    /** Zero-copy big-endian cursor over a ByteArray (avoids DataInputStream and per-string ByteArray allocations). */
    private class BinReader(private val buf: ByteArray, var pos: Int = 0) {
        fun readByte(): Int = buf[pos++].toInt()
        fun readUByte(): Int = buf[pos++].toInt() and 0xff
        fun readShort(): Int {
            val v = ((buf[pos].toInt() and 0xff) shl 8) or (buf[pos + 1].toInt() and 0xff)
            pos += 2
            return v.toShort().toInt()
        }
        fun readUShort(): Int {
            val v = ((buf[pos].toInt() and 0xff) shl 8) or (buf[pos + 1].toInt() and 0xff)
            pos += 2
            return v
        }
        fun readInt(): Int {
            val p = pos
            val v = ((buf[p].toInt() and 0xff) shl 24) or
                ((buf[p + 1].toInt() and 0xff) shl 16) or
                ((buf[p + 2].toInt() and 0xff) shl 8) or
                (buf[p + 3].toInt() and 0xff)
            pos = p + 4
            return v
        }
        fun readFloat(): Float = java.lang.Float.intBitsToFloat(readInt())
        fun readString(): String {
            val len = readInt()
            if (len == 0) return ""
            val s = String(buf, pos, len, StandardCharsets.UTF_8)
            pos += len
            return s
        }
        fun skip(n: Int) {
            pos += n
        }
    }

    private class Entry(val type: String, val name: String, val path: String?)

    private class CompiledPlurals(val quantities: Array<String>, val values: Array<String>)
    private class CompiledArray(val isInt: Boolean, val items: Array<String>)

    private class ValueChunk(
        val folderName: String,
        val ids: IntArray,
        val offsets: IntArray,
        val bytes: ByteArray,
    ) {
        fun get(id: Int): Any? {
            val idx = Arrays.binarySearch(ids, id)
            return if (idx >= 0) decodeEntry(offsets[idx]) else null
        }

        private fun decodeEntry(offset: Int): Any {
            val inp = BinReader(bytes, offset)
            return when (val tag = inp.readUByte()) {
                TAG_STRING -> inp.readString()
                TAG_PLURALS -> {
                    val n = inp.readUShort()
                    var hasRef = false
                    val qs = Array(n) { "" }
                    val vs = Array(n) { "" }
                    for (j in 0 until n) {
                        qs[j] = inp.readString()
                        val v = inp.readString()
                        vs[j] = v
                        if (v.startsWith("@string/")) hasRef = true
                    }
                    if (hasRef) {
                        CompiledPlurals(qs, vs)
                    } else {
                        val map = LinkedHashMap<String, CharSequence>(n * 2)
                        for (j in 0 until n) map[qs[j]] = vs[j]
                        ResValue(ResValue.Kind.PLURALS, map)
                    }
                }
                TAG_STRING_ARRAY -> {
                    val n = inp.readUShort()
                    var hasRef = false
                    val items = Array(n) { "" }
                    for (j in 0 until n) {
                        val v = inp.readString()
                        items[j] = v
                        if (v.startsWith("@string/")) hasRef = true
                    }
                    if (hasRef) CompiledArray(false, items)
                    else ResValue(ResValue.Kind.STRING_ARRAY, Array<CharSequence>(n) { items[it] })
                }
                TAG_INT_ARRAY_REFS -> {
                    val n = inp.readUShort()
                    val items = Array(n) { inp.readString() }
                    CompiledArray(true, items)
                }
                TAG_INT_ARRAY -> {
                    val n = inp.readUShort()
                    val arr = IntArray(n) { inp.readInt() }
                    ResValue(ResValue.Kind.INT_ARRAY, arr)
                }
                TAG_COLOR -> ResValue.color(inp.readInt())
                TAG_DIMEN -> ResValue.dimen(inp.readFloat(), inp.readUByte())
                TAG_INTEGER -> ResValue.integer(inp.readInt())
                TAG_BOOL -> ResValue.bool(inp.readUByte() != 0)
                TAG_REF -> ResValue.reference(inp.readInt())
                TAG_FW_REF -> {
                    val type = inp.readString()
                    val rName = inp.readString()
                    val raw = inp.readString()
                    val refId = FrameworkResources.INSTANCE.getIdentifier(type, rName)
                    if (refId != 0) ResValue.reference(refId) else ResValue.string(raw)
                }
                TAG_ATTR -> ResValue(ResValue.Kind.ATTRIBUTE, inp.readInt())
                TAG_FW_ATTR -> ResValue(ResValue.Kind.ATTRIBUTE, FrameworkResources.attrId(inp.readString()))
                TAG_RAW_STRING_VAL -> ResValue.string(inp.readString())
                else -> error("Unknown value tag $tag in $folderName/values.bin")
            }
        }
    }

    private class CompiledStyle(val parentId: Int, val attrIds: IntArray, val values: Array<ResValue>)

    private class StyleChunk(val ids: IntArray, val styles: Array<CompiledStyle>) {
        fun get(id: Int): CompiledStyle? {
            val idx = Arrays.binarySearch(ids, id)
            return if (idx >= 0) styles[idx] else null
        }
    }

    // Binary mode storage (compact flat arrays; per-type names/paths decoded lazily from indexBytes on demand)
    private val binaryMode: Boolean
    private var indexBytes: ByteArray = ByteArray(0)
    private var typeNameById: Array<String?> = emptyArray()
    private var typeIdByName: Map<String, Int> = emptyMap()
    private var entryCountsByType: IntArray = IntArray(0)
    private var namesOffsetByType: IntArray = IntArray(0)
    private var pathsOffsetByType: IntArray = IntArray(0)
    private var entryNamesByType: Array<Array<String>?> = emptyArray()
    private var entryPathsByType: Array<Array<String?>?> = emptyArray()
    private val typeDecodeLock = Any()
    private var binaryCandidates: List<Pair<String, Qualifiers>> = emptyList()
    private var folderFlags: Map<String, Int> = emptyMap()
    private var folderValueTypeMasks: Map<String, Int> = emptyMap()
    private val valueChunks = ConcurrentHashMap<String, ValueChunk>()
    private val styleChunks = ConcurrentHashMap<String, StyleChunk>()

    // XML fallback storage (used only when index.bin is absent)
    private val xmlEntries: HashMap<Int, Entry>?
    private val xmlIds: HashMap<String, Int>?
    private val xmlFolders: ConcurrentHashMap<String, Map<String, Element>>?
    private val xmlValueFiles: HashMap<String, List<String>>?
    private val xmlValueFolders: List<String>

    val isBinaryMode: Boolean get() = binaryMode
    internal val folderParseCountsForTest = ConcurrentHashMap<String, AtomicInteger>()
    internal val valueChunkLoadCountsForTest = ConcurrentHashMap<String, AtomicInteger>()
    internal val styleChunkLoadCountsForTest = ConcurrentHashMap<String, AtomicInteger>()

    /** Snapshot of loaded value chunk counts (folder -> load count), for diagnostics and tests. */
    fun valueChunkLoadCounts(): Map<String, Int> = valueChunkLoadCountsForTest.mapValues { it.value.get() }

    /** Snapshot of loaded style chunk counts (folder -> load count), for diagnostics and tests. */
    fun styleChunkLoadCounts(): Map<String, Int> = styleChunkLoadCountsForTest.mapValues { it.value.get() }

    init {
        val binStream = loader.getResourceAsStream("$root/index.bin")
        if (binStream != null) {
            binaryMode = true
            xmlEntries = null
            xmlIds = null
            xmlFolders = null
            xmlValueFiles = null
            xmlValueFolders = emptyList()
            loadBinaryIndex(binStream)
        } else {
            binaryMode = false
            val entries = HashMap<Int, Entry>()
            val ids = HashMap<String, Int>()
            val valueFiles = HashMap<String, List<String>>()
            val index = loader.getResourceAsStream("$root/index.txt") ?: throw FileNotFoundException("$root/index.txt")
            index.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    val parts = line.split(' ')
                    when (parts[0]) {
                        "#values" -> valueFiles[parts[1]] = parts.drop(2)
                        "#fwattr" -> FrameworkResources.attrId(parts[1])
                        else -> {
                            val id = parts[0].toLong(16).toInt()
                            val e = Entry(parts[1], parts[2], parts.getOrNull(3))
                            entries[id] = e
                            ids["${e.type}/${e.name}"] = id
                        }
                    }
                }
            }
            xmlEntries = entries
            xmlIds = ids
            xmlFolders = ConcurrentHashMap()
            xmlValueFiles = valueFiles
            xmlValueFolders = if (valueFiles.isNotEmpty()) valueFiles.keys.toList() else listOf("values")
        }
    }

    private fun loadBinaryIndex(stream: InputStream) {
        val bytes = stream.use { it.readBytes() }
        indexBytes = bytes
        val inp = BinReader(bytes)
        val magic = inp.readInt()
        check(magic == MAGIC_INDEX) { "Invalid index.bin magic: 0x${Integer.toHexString(magic)}" }
        val version = inp.readUShort()
        check(version == FORMAT_VERSION) { "Unsupported index.bin version: $version" }

        val fwAttrCount = inp.readInt()
        for (i in 0 until fwAttrCount) {
            FrameworkResources.attrId(inp.readString())
        }

        val typeCount = inp.readUShort()
        val maxTypeId = 32
        val typeNames = arrayOfNulls<String>(maxTypeId)
        val typeIds = HashMap<String, Int>(typeCount * 2)
        val counts = IntArray(maxTypeId)
        val namesOffsets = IntArray(maxTypeId) { -1 }
        val pathsOffsets = IntArray(maxTypeId) { -1 }

        for (t in 0 until typeCount) {
            val typeId = inp.readUByte()
            val typeName = inp.readString()
            val entryCount = inp.readInt()
            val hasPaths = inp.readUByte() != 0
            typeNames[typeId] = typeName
            typeIds[typeName] = typeId
            counts[typeId] = entryCount
            val namesByteLen = inp.readInt()
            namesOffsets[typeId] = inp.pos
            inp.skip(namesByteLen)
            if (hasPaths) {
                val pathsByteLen = inp.readInt()
                pathsOffsets[typeId] = inp.pos
                inp.skip(pathsByteLen)
            }
        }
        typeNameById = typeNames
        typeIdByName = typeIds
        entryCountsByType = counts
        namesOffsetByType = namesOffsets
        pathsOffsetByType = pathsOffsets
        entryNamesByType = arrayOfNulls(maxTypeId)
        entryPathsByType = arrayOfNulls(maxTypeId)

        val folderCount = inp.readInt()
        val cands = ArrayList<Pair<String, Qualifiers>>(folderCount)
        val flags = HashMap<String, Int>(folderCount * 2)
        val masks = HashMap<String, Int>(folderCount * 2)
        for (i in 0 until folderCount) {
            val folderName = inp.readString()
            val f = inp.readUByte()
            val typeMask = inp.readInt()
            val lang = inp.readString().ifEmpty { null }
            val region = inp.readString().ifEmpty { null }
            val nightByte = inp.readByte()
            val night = when (nightByte) {
                1 -> true
                0 -> false
                else -> null
            }
            val ver = inp.readShort()
            val orient = inp.readByte()
            val sw = inp.readShort()
            val w = inp.readShort()
            val h = inp.readShort()
            flags[folderName] = f
            masks[folderName] = typeMask
            cands.add(folderName to Qualifiers(lang, region, night, ver, orient, sw, w, h))
        }
        binaryCandidates = cands
        folderFlags = flags
        folderValueTypeMasks = masks
    }

    private fun namesForType(typeId: Int): Array<String>? {
        if (typeId < 0 || typeId >= entryNamesByType.size) return null
        entryNamesByType[typeId]?.let { return it }
        val offset = namesOffsetByType[typeId]
        if (offset < 0) return null
        synchronized(typeDecodeLock) {
            entryNamesByType[typeId]?.let { return it }
            val count = entryCountsByType[typeId]
            val r = BinReader(indexBytes, offset)
            val arr = Array(count) { r.readString() }
            entryNamesByType[typeId] = arr
            return arr
        }
    }

    private fun pathsForType(typeId: Int): Array<String?>? {
        if (typeId < 0 || typeId >= entryPathsByType.size) return null
        val offset = pathsOffsetByType[typeId]
        if (offset < 0) return null
        entryPathsByType[typeId]?.let { return it }
        synchronized(typeDecodeLock) {
            entryPathsByType[typeId]?.let { return it }
            val count = entryCountsByType[typeId]
            val r = BinReader(indexBytes, offset)
            val arr = arrayOfNulls<String>(count)
            for (i in 0 until count) {
                val p = r.readString()
                if (p.isNotEmpty()) arr[i] = p
            }
            entryPathsByType[typeId] = arr
            return arr
        }
    }

    // ------------------------------------------------------------------ index helpers

    private fun lookupId(type: String, normalizedName: String): Int {
        if (!binaryMode) return xmlIds!!["$type/$normalizedName"] ?: 0
        val typeId = typeIdByName[type] ?: return 0
        val names = namesForType(typeId) ?: return 0
        val idx = Arrays.binarySearch(names, normalizedName)
        return if (idx >= 0) (0x7f shl 24) or (typeId shl 16) or idx else 0
    }

    private fun binaryTypeOf(id: Int): String? {
        if ((id ushr 24) != 0x7f) return null
        val typeId = (id ushr 16) and 0xff
        val idx = id and 0xffff
        if (typeId >= entryCountsByType.size || idx >= entryCountsByType[typeId]) return null
        return typeNameById[typeId]
    }

    private fun binaryPathOf(id: Int): String? {
        val typeId = (id ushr 16) and 0xff
        val idx = id and 0xffff
        val paths = pathsForType(typeId) ?: return null
        return paths.getOrNull(idx)
    }

    // ------------------------------------------------------------------ configuration matching

    /** Qualifiers of a values folder, null when one of them can't match this platform */
    private class Qualifiers(
        val language: String?, val region: String?, val night: Boolean?, val version: Int,
        val orientation: Int, val sw: Int, val w: Int, val h: Int,
    )

    private fun parseQualifiers(folder: String): Qualifiers? {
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
                q == "land" -> orientation = Configuration.ORIENTATION_LANDSCAPE
                q == "port" -> orientation = Configuration.ORIENTATION_PORTRAIT
                q == "ldltr" -> {}
                q.matches(Regex("v\\d+")) -> version = q.drop(1).toInt()
                q.matches(Regex("sw\\d+dp")) -> sw = q.drop(2).dropLast(2).toInt()
                q.matches(Regex("w\\d+dp")) -> w = q.drop(1).dropLast(2).toInt()
                q.matches(Regex("h\\d+dp")) -> h = q.drop(1).dropLast(2).toInt()
                q in setOf("normal", "long", "notlong", "notround", "nokeys", "finger", "keyshidden") -> {}
                else -> return null // television, watch, car, xlarge, ldrtl, mcc, round ... never match here
            }
            i++
        }
        return Qualifiers(language, region, night, version, orientation, sw, w, h)
    }

    private data class SelectionKey(
        val locale: Locale?, val night: Boolean, val orientation: Int,
        val sw: Int, val w: Int, val h: Int,
    )

    private class Selection(val folders: List<String>) {
        val values = ConcurrentHashMap<Int, ResValue>()
        val styles = ConcurrentHashMap<Int, Map<Int, ResValue>>()
    }

    private val candidates: List<Pair<String, Qualifiers>> by lazy {
        if (binaryMode) binaryCandidates
        else xmlValueFolders.mapNotNull { name -> parseQualifiers(name)?.let { name to it } }
    }

    private fun distinctSortedInts(cands: List<Pair<String, Qualifiers>>, extract: (Qualifiers) -> Int): IntArray {
        val set = HashSet<Int>(16)
        for (i in cands.indices) set.add(extract(cands[i].second))
        val arr = IntArray(set.size)
        var idx = 0
        for (v in set) arr[idx++] = v
        Arrays.sort(arr)
        return arr
    }

    // Two widths between the same resource breakpoints always select the same folders.
    // Avoid retaining a separate set of strings and styles for every pixel of a resize.
    private val smallestWidths: IntArray by lazy { distinctSortedInts(candidates) { it.sw } }
    private val widths: IntArray by lazy { distinctSortedInts(candidates) { it.w } }
    private val heights: IntArray by lazy { distinctSortedInts(candidates) { it.h } }

    private fun IntArray.threshold(size: Int): Int {
        for (i in lastIndex downTo 0) if (this[i] <= size) return this[i]
        return 0
    }

    private fun matches(q: Qualifiers, config: SelectionKey): Boolean {
        val locale = config.locale
        if (q.language != null) {
            val lang = locale?.language ?: return false
            val matchesLang = when (lang) {
                "he", "iw" -> q.language == "iw" || q.language == "he"
                "id", "in" -> q.language == "in" || q.language == "id"
                "yi", "ji" -> q.language == "ji" || q.language == "yi"
                else -> q.language == lang
            }
            if (!matchesLang) return false
            if (q.region != null && q.region != locale.country) return false
        }
        if (q.night != null && q.night != config.night) return false
        if (q.version > 34) return false
        if (q.orientation != 0 && q.orientation != config.orientation) return false
        if (q.sw > 0 && config.sw < q.sw) return false
        if (q.w > 0 && config.w < q.w) return false
        if (q.h > 0 && config.h < q.h) return false
        return true
    }

    private val selections = ConcurrentHashMap<SelectionKey, Selection>()

    private fun selectionFor(config: Configuration): Selection {
        val key = SelectionKey(
            config.locale, config.isNightModeActive(), config.orientation,
            smallestWidths.threshold(config.smallestScreenWidthDp),
            widths.threshold(config.screenWidthDp),
            heights.threshold(config.screenHeightDp),
        )
        return selections.computeIfAbsent(key) { snapshot ->
            val cands = candidates
            val matched = ArrayList<Pair<String, Qualifiers>>(16)
            for (i in cands.indices) {
                val pair = cands[i]
                if (matches(pair.second, snapshot)) matched.add(pair)
            }
            matched.sortWith(FOLDER_COMPARATOR)
            val ordered = ArrayList<String>(matched.size)
            for (i in matched.indices) ordered.add(matched[i].first)
            Selection(ordered)
        }
    }

    /** Warms the non-style value tier that [config] needs (never loads style chunks in binary mode). */
    fun warm(config: Configuration) {
        if (binaryMode) {
            for (f in selectionFor(config).folders) {
                if (((folderFlags[f] ?: 0) and FOLDER_HAS_VALUES) != 0) {
                    valueChunk(f)
                }
            }
        } else {
            for (f in selectionFor(config).folders) folder(f)
        }
    }

    // ------------------------------------------------------------------ binary chunk loading

    private fun readEncodedValue(inp: BinReader): ResValue = when (val tag = inp.readUByte()) {
        TAG_COLOR -> ResValue.color(inp.readInt())
        TAG_DIMEN -> ResValue.dimen(inp.readFloat(), inp.readUByte())
        TAG_INTEGER -> ResValue.integer(inp.readInt())
        TAG_BOOL -> ResValue.bool(inp.readUByte() != 0)
        TAG_REF -> ResValue.reference(inp.readInt())
        TAG_FW_REF -> {
            val type = inp.readString()
            val name = inp.readString()
            val raw = inp.readString()
            val id = FrameworkResources.INSTANCE.getIdentifier(type, name)
            if (id != 0) ResValue.reference(id) else ResValue.string(raw)
        }
        TAG_ATTR -> ResValue(ResValue.Kind.ATTRIBUTE, inp.readInt())
        TAG_FW_ATTR -> ResValue(ResValue.Kind.ATTRIBUTE, FrameworkResources.attrId(inp.readString()))
        TAG_RAW_STRING_VAL -> ResValue.string(inp.readString())
        else -> error("Unknown encoded value tag: $tag")
    }

    private fun valueChunk(name: String): ValueChunk? {
        if (((folderFlags[name] ?: 0) and FOLDER_HAS_VALUES) == 0) return null
        return valueChunks.computeIfAbsent(name) {
            valueChunkLoadCountsForTest.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
            val stream = loader.getResourceAsStream("$root/$name/values.bin")
                ?: return@computeIfAbsent ValueChunk(name, IntArray(0), IntArray(0), ByteArray(0))
            val bytes = stream.use { it.readBytes() }
            val inp = BinReader(bytes)
            val magic = inp.readInt()
            check(magic == MAGIC_VALUES) { "Invalid $name/values.bin magic: 0x${Integer.toHexString(magic)}" }
            val version = inp.readUShort()
            check(version == FORMAT_VERSION) { "Unsupported $name/values.bin version: $version" }
            val count = inp.readInt()
            val ids = IntArray(count)
            for (i in 0 until count) ids[i] = inp.readInt()
            val offsets = IntArray(count)
            for (i in 0 until count) offsets[i] = inp.readInt()
            ValueChunk(name, ids, offsets, bytes)
        }
    }

    private fun styleChunk(name: String): StyleChunk? {
        if (((folderFlags[name] ?: 0) and FOLDER_HAS_STYLES) == 0) return null
        return styleChunks.computeIfAbsent(name) {
            styleChunkLoadCountsForTest.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
            val stream = loader.getResourceAsStream("$root/$name/styles.bin")
                ?: return@computeIfAbsent StyleChunk(IntArray(0), emptyArray())
            val bytes = stream.use { it.readBytes() }
            val inp = BinReader(bytes)
            val magic = inp.readInt()
            check(magic == MAGIC_STYLES) { "Invalid $name/styles.bin magic: 0x${Integer.toHexString(magic)}" }
            val version = inp.readUShort()
            check(version == FORMAT_VERSION) { "Unsupported $name/styles.bin version: $version" }
            val count = inp.readInt()
            val ids = IntArray(count)
            val styles = Array(count) {
                ids[it] = inp.readInt()
                val parentId = inp.readInt()
                val itemCount = inp.readUShort()
                val attrIds = IntArray(itemCount)
                val vals = Array(itemCount) { j ->
                    val kind = inp.readUByte()
                    attrIds[j] = if (kind == ATTR_KIND_APP) inp.readInt() else FrameworkResources.attrId(inp.readString())
                    readEncodedValue(inp)
                }
                CompiledStyle(parentId, attrIds, vals)
            }
            StyleChunk(ids, styles)
        }
    }

    private fun findCompiledValue(id: Int, config: Selection): Any? {
        val typeBit = 1 shl ((id ushr 16) and 0xff)
        for (f in config.folders) {
            val mask = folderValueTypeMasks[f] ?: 0
            if ((mask and typeBit) == 0) continue
            valueChunk(f)?.get(id)?.let { return it }
        }
        return null
    }

    private fun findCompiledStyle(id: Int, config: Selection): CompiledStyle? {
        for (f in config.folders) {
            styleChunk(f)?.get(id)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ XML fallback loading

    private fun folder(name: String): Map<String, Element> = xmlFolders!!.computeIfAbsent(name) {
        folderParseCountsForTest.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
        val map = HashMap<String, Element>()
        val dbf = DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        val builder = dbf.newDocumentBuilder()
        val list = xmlValueFiles!![name] ?: listOf("strings.xml", "arrays.xml", "colors.xml", "dimens.xml", "styles.xml", "attrs.xml")
        // later files override earlier ones: the libraries are listed before the app
        for (file in list) {
            val stream = loader.getResourceAsStream("$root/$name/$file") ?: continue
            try {
                val doc = stream.use { builder.parse(it) }
                val nodes = doc.documentElement.childNodes
                for (i in 0 until nodes.length) {
                    val e = nodes.item(i) as? Element ?: continue
                    val type = when (e.tagName) {
                        "string" -> "string"
                        "plurals" -> "plurals"
                        "string-array", "integer-array", "array" -> "array"
                        "color" -> "color"
                        "dimen" -> "dimen"
                        "integer" -> "integer"
                        "bool" -> "bool"
                        "fraction" -> "fraction"
                        "style" -> "style"
                        "drawable" -> "drawable"
                        "item" -> e.getAttribute("type").takeIf { it.isNotEmpty() } ?: continue
                        else -> continue
                    }
                    map["$type/${e.getAttribute("name").replace('.', '_')}"] = e
                }
            } catch (t: Throwable) {
                android.util.Log.w("Resources", "Failed to parse $name/$file: ${t.message}")
            }
        }
        map
    }

    private fun element(type: String, name: String, config: Selection): Element? {
        val path = "$type/$name"
        for (f in config.folders) {
            folder(f)[path]?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------ values

    override fun get(id: Int, config: Configuration): ResValue? {
        if (binaryMode) {
            val type = binaryTypeOf(id) ?: return null
            val selection = selectionFor(config)
            selection.values[id]?.let { return it }
            val value = resolveBinary(id, type, selection) ?: return null
            return selection.values.putIfAbsent(id, value) ?: value
        }
        val e = xmlEntries!![id] ?: return null
        val selection = selectionFor(config)
        selection.values[id]?.let { return it }
        val value = resolveXml(e, selection) ?: return null
        return selection.values.putIfAbsent(id, value) ?: value
    }

    private fun resolveBinary(id: Int, type: String, config: Selection): ResValue? {
        val path = binaryPathOf(id)
        if (path != null && type != "string") {
            return ResValue.file(path)
        }
        when (type) {
            "id", "attr", "style" -> return ResValue(ResValue.Kind.ID, id)
            "string" -> {
                val v = findCompiledValue(id, config) ?: return null
                if (v is String) return ResValue.string(resolveTextBinary(v, config))
                if (v is ResValue) return v
                return null
            }
            "plurals" -> {
                val v = findCompiledValue(id, config) ?: return null
                if (v is ResValue) return v
                if (v is CompiledPlurals) {
                    val map = LinkedHashMap<String, CharSequence>(v.quantities.size * 2)
                    for (i in v.quantities.indices) {
                        map[v.quantities[i]] = resolveTextBinary(v.values[i], config)
                    }
                    return ResValue(ResValue.Kind.PLURALS, map)
                }
                return null
            }
            "array" -> {
                val v = findCompiledValue(id, config) ?: return null
                if (v is ResValue) return v
                if (v is CompiledArray) {
                    val resolved = v.items.map { resolveTextBinary(it, config) }
                    return if (v.isInt) ResValue(ResValue.Kind.INT_ARRAY, resolved.map { it.trim().toIntOrNull() ?: 0 }.toIntArray())
                    else ResValue(ResValue.Kind.STRING_ARRAY, resolved.map { it as CharSequence }.toTypedArray())
                }
                return null
            }
            "color", "dimen", "integer", "fraction", "drawable" -> {
                val v = findCompiledValue(id, config) ?: return null
                if (v is ResValue) return v
                if (v is String) return parseValue(v)
                return null
            }
            "bool" -> {
                val v = findCompiledValue(id, config) ?: return null
                if (v is ResValue) {
                    return if (v.kind == ResValue.Kind.REFERENCE || v.kind == ResValue.Kind.BOOL) v else ResValue.bool(false)
                }
                return null
            }
            else -> return null
        }
    }

    private fun resolveXml(e: Entry, config: Selection): ResValue? {
        if (e.path != null && e.type != "string") {
            // a values item can shadow a file of the same name only in the libraries (colors, drawables)
            return ResValue.file(e.path)
        }
        return when (e.type) {
            "string" -> element("string", e.name, config)?.let { el -> ResValue.string(resolveTextXml(withDom(el) { textOf(it) }, config)) }
            "plurals" -> element("plurals", e.name, config)?.let { el ->
                val raw = withDom(el) {
                    val map = LinkedHashMap<String, String>()
                    val items = it.getElementsByTagName("item")
                    for (i in 0 until items.length) {
                        val item = items.item(i) as Element
                        map[item.getAttribute("quantity")] = textOf(item)
                    }
                    map
                }
                val map = LinkedHashMap<String, CharSequence>(raw.size)
                for ((k, v) in raw) map[k] = resolveTextXml(v, config)
                ResValue(ResValue.Kind.PLURALS, map)
            }
            "array" -> element("array", e.name, config)?.let { el ->
                val (tagName, rawValues) = withDom(el) {
                    val items = it.getElementsByTagName("item")
                    it.tagName to (0 until items.length).map { idx -> textOf(items.item(idx) as Element) }
                }
                val values = rawValues.map { resolveTextXml(it, config) }
                if (tagName == "integer-array") ResValue(ResValue.Kind.INT_ARRAY, values.map { it.toString().trim().toIntOrNull() ?: 0 }.toIntArray())
                else ResValue(ResValue.Kind.STRING_ARRAY, values.map { it as CharSequence }.toTypedArray())
            }
            "color", "dimen", "integer", "fraction", "drawable" -> element(e.type, e.name, config)?.let { el -> parseValue(withDom(el) { it.textContent.trim() }) }
            "bool" -> element("bool", e.name, config)?.let { el ->
                val raw = withDom(el) { it.textContent.trim() }
                parseValue(raw).let { v -> if (v.kind == ResValue.Kind.REFERENCE) v else ResValue.bool(raw == "true") }
            }
            "id", "attr", "style" -> ResValue(ResValue.Kind.ID, xmlIds!!["${e.type}/${e.name}"] ?: 0)
            else -> null
        }
    }

    /** Xerces DOM nodes mutate internal NodeListCache during reads; synchronize per-Document on cache misses. */
    private inline fun <T> withDom(el: Element, block: (Element) -> T): T =
        synchronized(el.ownerDocument ?: el) { block(el) }

    /** A value written in XML: references (also to the framework), theme attributes, colors, dimensions */
    fun parseValue(raw: String): ResValue {
        if (raw.startsWith("@")) {
            if (raw == "@null" || raw == "@empty") return ResValue.reference(0)
            val body = raw.removePrefix("@").removePrefix("+").removePrefix("*")
            if (body.startsWith("android:")) {
                val ref = body.removePrefix("android:")
                val id = FrameworkResources.INSTANCE.getIdentifier(ref.substringBefore('/'), ref.substringAfter('/'))
                return if (id != 0) ResValue.reference(id) else ResValue.string(raw)
            }
            val ref = body.substringAfter(':')
            val id = lookupId(ref.substringBefore('/'), ref.substringAfter('/').replace('.', '_'))
            return if (id != 0) ResValue.reference(id) else ResValue.string(raw)
        }
        if (raw.startsWith("?")) {
            val body = raw.removePrefix("?")
            val name = body.substringAfterLast('/').substringAfterLast(':')
            val id = if (body.startsWith("android:")) FrameworkResources.attrId(name) else lookupId("attr", name)
            return ResValue(ResValue.Kind.ATTRIBUTE, id)
        }
        if (raw.startsWith("#")) return ResValue.color(ResourceSupport.parseColor(raw))
        ResourceSupport.parseDimension(raw)?.let { return ResValue.dimen(it.first, it.second) }
        raw.toIntOrNull()?.let { return ResValue.integer(it) }
        if (raw == "true" || raw == "false") return ResValue.bool(raw == "true")
        return ResValue.string(raw)
    }

    // ------------------------------------------------------------------ styles

    /** Id of the attribute an item of a style names ("android:padding", "cornerRadius") */
    fun attrIdOf(itemName: String): Int =
        if (itemName.startsWith("android:")) FrameworkResources.attrId(itemName.removePrefix("android:"))
        else lookupId("attr", itemName.substringAfter(':'))

    /**
     * The items of a style with those of its parents (explicit parent="..." or the name prefix before
     * the last dot), keyed by attribute id
     */
    override fun getStyle(styleId: Int, config: Configuration): Map<Int, ResValue> {
        if (binaryMode) {
            if (binaryTypeOf(styleId) != "style") return emptyMap()
            val selection = selectionFor(config)
            return selection.styles.computeIfAbsent(styleId) { styleItemsBinary(styleId, selection, HashSet()) }
        }
        val e = xmlEntries!![styleId] ?: return emptyMap()
        if (e.type != "style") return emptyMap()
        val selection = selectionFor(config)
        return selection.styles.computeIfAbsent(styleId) { styleItemsXml(e.name, selection, HashSet()) }
    }

    private fun styleItemsBinary(styleId: Int, config: Selection, seen: MutableSet<Int>): Map<Int, ResValue> {
        if (!seen.add(styleId)) return emptyMap()
        val style = findCompiledStyle(styleId, config) ?: return emptyMap()
        val result = LinkedHashMap<Int, ResValue>()
        if (style.parentId != 0) result.putAll(styleItemsBinary(style.parentId, config, seen))
        for (i in style.attrIds.indices) {
            val attr = style.attrIds[i]
            if (attr == 0) continue
            result[attr] = style.values[i]
        }
        return result
    }

    private fun styleItemsXml(name: String, config: Selection, seen: MutableSet<String>): Map<Int, ResValue> {
        if (!seen.add(name)) return emptyMap()
        val el = element("style", name, config) ?: return emptyMap()
        val result = LinkedHashMap<Int, ResValue>()
        val (parent, itemPairs) = withDom(el) {
            val p = when {
                it.hasAttribute("parent") -> it.getAttribute("parent").takeIf { s -> s.isNotEmpty() }
                    ?.removePrefix("@style/")?.removePrefix("@android:style/")?.removePrefix("android:")?.takeIf { _ -> !it.getAttribute("parent").contains("android:") }
                it.getAttribute("name").contains('.') -> it.getAttribute("name").substringBeforeLast('.')
                else -> null
            }
            val items = it.getElementsByTagName("item")
            val pairs = ArrayList<Pair<String, String>>(items.length)
            for (i in 0 until items.length) {
                val item = items.item(i) as Element
                pairs.add(item.getAttribute("name") to item.textContent.trim())
            }
            p to pairs
        }
        if (parent != null) result.putAll(styleItemsXml(parent.replace('.', '_'), config, seen))
        for ((itemName, itemText) in itemPairs) {
            val attr = attrIdOf(itemName)
            if (attr == 0) continue
            result[attr] = parseValue(itemText)
        }
        return result
    }

    // ------------------------------------------------------------------ attribute formats

    /** Enum / flag values of every attribute declared in the default values (top level or in styleables) */
    private val attrFormats: Map<String, Map<String, Int>> by lazy {
        if (binaryMode) loadBinaryAttrFormats() else loadXmlAttrFormats()
    }

    private fun loadBinaryAttrFormats(): Map<String, Map<String, Int>> {
        val stream = loader.getResourceAsStream("$root/attr-formats.bin") ?: return emptyMap()
        val bytes = stream.use { it.readBytes() }
        val inp = BinReader(bytes)
        val magic = inp.readInt()
        check(magic == MAGIC_ATTRS) { "Invalid attr-formats.bin magic: 0x${Integer.toHexString(magic)}" }
        val version = inp.readUShort()
        check(version == FORMAT_VERSION) { "Unsupported attr-formats.bin version: $version" }
        val attrCount = inp.readInt()
        val result = HashMap<String, Map<String, Int>>(attrCount * 2)
        for (i in 0 until attrCount) {
            val attrName = inp.readString()
            val entryCount = inp.readUShort()
            val values = LinkedHashMap<String, Int>(entryCount * 2)
            for (j in 0 until entryCount) {
                val k = inp.readString()
                val v = inp.readInt()
                values[k] = v
            }
            result[attrName] = values
        }
        return result
    }

    private fun loadXmlAttrFormats(): Map<String, Map<String, Int>> {
        val result = HashMap<String, Map<String, Int>>()
        val dbf = DocumentBuilderFactory.newInstance()
        dbf.isNamespaceAware = true
        val builder = dbf.newDocumentBuilder()
        for (file in xmlValueFiles!!["values"] ?: emptyList()) {
            val stream = loader.getResourceAsStream("$root/values/$file") ?: continue
            try {
                val doc = stream.use { builder.parse(it) }
                val attrs = doc.getElementsByTagName("attr")
                for (i in 0 until attrs.length) {
                    val a = attrs.item(i) as Element
                    val values = LinkedHashMap<String, Int>()
                    val kids = a.childNodes
                    for (j in 0 until kids.length) {
                        val k = kids.item(j) as? Element ?: continue
                        if (k.tagName != "enum" && k.tagName != "flag") continue
                        val v = k.getAttribute("value").trim()
                        values[k.getAttribute("name")] = (if (v.startsWith("0x") || v.startsWith("0X")) java.lang.Long.parseLong(v.substring(2), 16) else v.toLong()).toInt()
                    }
                    if (values.isNotEmpty()) result[a.getAttribute("name").substringAfter(':')] = values
                }
            } catch (t: Throwable) {
                android.util.Log.w("Resources", "Failed to read attributes of values/$file: ${t.message}")
            }
        }
        return result
    }

    /** name -> value of the enums / flags of an attribute */
    fun attrValues(name: String): Map<String, Int>? = attrFormats[name]

    // ------------------------------------------------------------------ strings

    /** "@string/x" references inside string/array items (binary mode) */
    private fun resolveTextBinary(text: String, config: Selection, depth: Int = 0): String {
        if (depth < 16 && text.startsWith("@string/")) {
            val name = text.removePrefix("@string/")
            val targetId = lookupId("string", name)
            if (targetId != 0) {
                val raw = findCompiledValue(targetId, config)
                if (raw is String) return resolveTextBinary(raw, config, depth + 1)
            }
        }
        return text
    }

    /** "@string/x" references inside string/array items (XML fallback mode) */
    private fun resolveTextXml(text: String, config: Selection): String {
        if (text.startsWith("@string/")) {
            val name = text.removePrefix("@string/")
            return element("string", name, config)?.let { el -> resolveTextXml(withDom(el) { textOf(it) }, config) } ?: text
        }
        return text
    }

    /** Inner text of a string element with aapt processing (quotes, escapes, whitespace) */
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

    override fun getIdentifier(type: String, name: String): Int = lookupId(type, name.replace('.', '_'))

    override fun getResourceName(id: Int): String? {
        if (binaryMode) {
            if ((id ushr 24) != 0x7f) return null
            val typeId = (id ushr 16) and 0xff
            val idx = id and 0xffff
            val type = typeNameById.getOrNull(typeId) ?: return null
            val name = namesForType(typeId)?.getOrNull(idx) ?: return null
            return "$packageName:$type/$name"
        }
        return xmlEntries!![id]?.let { "$packageName:${it.type}/${it.name}" }
    }

    override fun getPackageName(): String = packageName

    override fun openFile(path: String): InputStream =
        loader.getResourceAsStream("$root/$path") ?: throw FileNotFoundException(path)

    override fun isBinaryXml(path: String): Boolean = false

    /** Resource name for an id without package, e.g. "string/app_name" */
    fun nameOf(id: Int): String? {
        if (binaryMode) {
            if ((id ushr 24) != 0x7f) return null
            val typeId = (id ushr 16) and 0xff
            val idx = id and 0xffff
            val type = typeNameById.getOrNull(typeId) ?: return null
            val name = namesForType(typeId)?.getOrNull(idx) ?: return null
            return "$type/$name"
        }
        return xmlEntries!![id]?.let { "${it.type}/${it.name}" }
    }
}
