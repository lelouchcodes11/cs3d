package com.lagradost.desktop.player

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM ISO/IEC 23001-7 (CENC / CBCS) fMP4 decryptor used by [DashProxy] on Linux so system `libmpv`
 * (whose FFmpeg lacks the plural `cenc_decryption_keys` option) can play multi-KID ClearKey DASH streams
 * as ordinary plaintext fMP4 without shipping custom native binaries.
 *
 * - Init segments (`moov`): extracts per-track encryption metadata (`tenc`, `schm`, `frma`, `trex`),
 *   rewrites encrypted sample entries (`encv`/`enca`/`encs`/`enct`) to their original `frma` fourcc,
 *   and strips `sinf` (containing `frma`, `schm`, `schi`, `tenc`) and `pssh` boxes.
 * - Media segments (`moof` + `mdat`): parses `tfhd`, `trun`, `senc` (or `saio`/`saiz` fallback),
 *   decrypts AES-128-CTR (`cenc`/`cens`) and AES-128-CBC pattern (`cbcs`/`cbc1`) samples in-place,
 *   and replaces `senc`/`saiz`/`saio` boxes in `moof` with same-size `free` boxes so `trun.data_offset`
 *   and `sidx` byte offsets remain exact.
 */
internal object CencDecryptor {
    data class TrackEncryptionInfo(
        val trackId: Int,
        val schemeType: String,
        val isProtected: Boolean,
        val perSampleIvSize: Int,
        val defaultKidHex: String,
        val cryptByteBlock: Int = 0,
        val skipByteBlock: Int = 0,
        val constantIv: ByteArray? = null,
        val defaultSampleSize: Int = 0,
    )

    data class InitResult(
        val bytes: ByteArray,
        val tracks: Map<Int, TrackEncryptionInfo>,
        val modified: Boolean,
    )

    private data class Box(
        val type: String,
        val start: Int,
        val headerSize: Int,
        val size: Int,
    ) {
        val payloadStart: Int get() = start + headerSize
        val end: Int get() = start + size
    }

    private data class Subsample(val clearBytes: Int, val protectedBytes: Int)

    private data class SampleAux(val iv: ByteArray, val subsamples: List<Subsample>)

    private data class TrunInfo(
        val sampleCount: Int,
        val dataOffsetPresent: Boolean,
        val dataOffset: Int,
        val sampleSizes: IntArray,
    )

    private val ENCRYPTED_SAMPLE_ENTRIES = setOf("encv", "enca", "encs", "enct")
    private val STRIP_MOOF_BOXES = setOf("senc", "saiz", "saio")

    fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.trim().replace("-", "")
        if (clean.length != 32) return null
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String {
        val sb = StringBuilder(length * 2)
        for (i in offset until offset + length) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private fun readU16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun readU24(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 16) or
            ((data[off + 1].toInt() and 0xFF) shl 8) or
            (data[off + 2].toInt() and 0xFF)

    private fun readS32(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 24) or
            ((data[off + 1].toInt() and 0xFF) shl 16) or
            ((data[off + 2].toInt() and 0xFF) shl 8) or
            (data[off + 3].toInt() and 0xFF)

    private fun readU32(data: ByteArray, off: Int): Long = readS32(data, off).toLong() and 0xFFFF_FFFFL

    private fun readS64(data: ByteArray, off: Int): Long =
        ByteBuffer.wrap(data, off, 8).order(ByteOrder.BIG_ENDIAN).long

    private fun writeS32(data: ByteArray, off: Int, value: Int) {
        data[off] = ((value ushr 24) and 0xFF).toByte()
        data[off + 1] = ((value ushr 16) and 0xFF).toByte()
        data[off + 2] = ((value ushr 8) and 0xFF).toByte()
        data[off + 3] = (value and 0xFF).toByte()
    }

    private fun readFourcc(data: ByteArray, off: Int): String =
        String(data, off, 4, Charsets.ISO_8859_1)

    private fun readBoxes(data: ByteArray, start: Int, end: Int): List<Box> {
        val out = ArrayList<Box>()
        var pos = start
        while (pos + 8 <= end) {
            val rawSize = readU32(data, pos)
            val type = readFourcc(data, pos + 4)
            val headerSize: Int
            val boxSize: Long
            when (rawSize) {
                0L -> {
                    headerSize = 8
                    boxSize = (end - pos).toLong()
                }
                1L -> {
                    if (pos + 16 > end) break
                    headerSize = 16
                    boxSize = readS64(data, pos + 8)
                }
                else -> {
                    headerSize = 8
                    boxSize = rawSize
                }
            }
            if (boxSize < headerSize || pos + boxSize > end) break
            out.add(Box(type, pos, headerSize, boxSize.toInt()))
            pos += boxSize.toInt()
        }
        return out
    }

    private fun buildBox(type: String, payload: ByteArray): ByteArray {
        val out = ByteArray(8 + payload.size)
        writeS32(out, 0, out.size)
        val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(typeBytes, 0, out, 4, 4)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    private fun buildFreeBox(size: Int): ByteArray {
        require(size >= 8) { "Invalid box size for free padding: $size" }
        val out = ByteArray(size)
        writeS32(out, 0, size)
        out[4] = 'f'.code.toByte()
        out[5] = 'r'.code.toByte()
        out[6] = 'e'.code.toByte()
        out[7] = 'e'.code.toByte()
        return out
    }

    /**
     * Parses a segment that may contain `moov` (init), `moof`+`mdat` (media), or both.
     * Any `moov` protection boxes are stripped and recorded; any `moof`+`mdat` samples are decrypted.
     */
    fun processSegment(
        data: ByteArray,
        keysByKid: Map<String, ByteArray>,
        lookupTrack: (trackId: Int) -> TrackEncryptionInfo?,
        onTracksParsed: (Map<Int, TrackEncryptionInfo>) -> Unit = {},
    ): ByteArray {
        if (data.size < 8 || keysByKid.isEmpty()) return data
        val topBoxes = readBoxes(data, 0, data.size)
        if (topBoxes.isEmpty()) return data
        val hasMoov = topBoxes.any { it.type == "moov" }
        val hasMoof = topBoxes.any { it.type == "moof" }
        if (!hasMoov && !hasMoof) return data

        var working = data
        val localTracks = HashMap<Int, TrackEncryptionInfo>()
        if (hasMoov) {
            val init = processInitSegment(working)
            if (init.tracks.isNotEmpty()) {
                localTracks.putAll(init.tracks)
                onTracksParsed(init.tracks)
            }
            if (init.modified) working = init.bytes
        }
        if (hasMoof) {
            working = processMediaSegment(working, keysByKid) { tid ->
                localTracks[tid] ?: lookupTrack(tid)
            }
        }
        return working
    }

    /**
     * Rewrites an fMP4 init segment (or combined segment's `moov` box):
     * extracts [TrackEncryptionInfo] for each encrypted track, restores original `frma` fourcc on
     * `encv`/`enca`/`encs`/`enct`, strips `sinf` and `pssh` boxes, and updates enclosing box sizes.
     */
    fun processInitSegment(data: ByteArray): InitResult {
        val topBoxes = readBoxes(data, 0, data.size)
        if (topBoxes.none { it.type == "moov" || it.type == "pssh" }) {
            return InitResult(data, emptyMap(), modified = false)
        }
        val tracks = LinkedHashMap<Int, TrackEncryptionInfo>()
        var modified = false
        val out = ByteArrayOutputStream(data.size)
        var cursor = 0
        for (box in topBoxes) {
            if (box.start > cursor) out.write(data, cursor, box.start - cursor)
            when (box.type) {
                "pssh" -> {
                    modified = true
                    out.write(buildFreeBox(box.size))
                }
                "moov" -> {
                    val (moovBytes, moovModified) = rewriteMoov(data, box, tracks)
                    if (moovModified) {
                        modified = true
                        out.write(moovBytes)
                    } else {
                        out.write(data, box.start, box.size)
                    }
                }
                else -> out.write(data, box.start, box.size)
            }
            cursor = box.end
        }
        if (cursor < data.size) out.write(data, cursor, data.size - cursor)
        return InitResult(if (modified) out.toByteArray() else data, tracks, modified)
    }

    private fun rewriteMoov(
        data: ByteArray,
        moov: Box,
        tracksOut: MutableMap<Int, TrackEncryptionInfo>,
    ): Pair<ByteArray, Boolean> {
        val children = readBoxes(data, moov.payloadStart, moov.end)
        val trexDefaultSizes = HashMap<Int, Int>()
        for (child in children) {
            if (child.type == "mvex") {
                for (mvChild in readBoxes(data, child.payloadStart, child.end)) {
                    if (mvChild.type == "trex" && mvChild.size - mvChild.headerSize >= 24) {
                        val p = mvChild.payloadStart
                        val trackId = readS32(data, p + 4)
                        val defaultSampleSize = readS32(data, p + 16)
                        trexDefaultSizes[trackId] = defaultSampleSize
                    }
                }
            }
        }
        var modified = false
        val payload = ByteArrayOutputStream(moov.size)
        for (child in children) {
            when (child.type) {
                "pssh" -> {
                    modified = true
                    payload.write(buildFreeBox(child.size))
                }
                "trak" -> {
                    val (trakBytes, trakModified) = rewriteTrak(data, child, trexDefaultSizes, tracksOut)
                    if (trakModified) {
                        modified = true
                        payload.write(trakBytes)
                    } else {
                        payload.write(data, child.start, child.size)
                    }
                }
                else -> payload.write(data, child.start, child.size)
            }
        }
        return if (modified) buildBox("moov", payload.toByteArray()) to true else ByteArray(0) to false
    }

    private fun rewriteTrak(
        data: ByteArray,
        trak: Box,
        trexDefaultSizes: Map<Int, Int>,
        tracksOut: MutableMap<Int, TrackEncryptionInfo>,
    ): Pair<ByteArray, Boolean> {
        val children = readBoxes(data, trak.payloadStart, trak.end)
        var trackId = 1
        for (c in children) {
            if (c.type == "tkhd" && c.size - c.headerSize >= 16) {
                val version = data[c.payloadStart].toInt() and 0xFF
                val idOff = if (version == 1) c.payloadStart + 20 else c.payloadStart + 12
                if (idOff + 4 <= c.end) trackId = readS32(data, idOff)
            }
        }
        var modified = false
        val payload = ByteArrayOutputStream(trak.size)
        for (c in children) {
            if (c.type == "mdia") {
                val (b, m) = rewriteContainer(data, c) { sub ->
                    if (sub.type == "minf") {
                        rewriteContainer(data, sub) { minfSub ->
                            if (minfSub.type == "stbl") {
                                rewriteContainer(data, minfSub) { stblSub ->
                                    if (stblSub.type == "stsd") {
                                        rewriteStsd(data, stblSub, trackId, trexDefaultSizes[trackId] ?: 0, tracksOut)
                                    } else {
                                        null
                                    }
                                }
                            } else {
                                null
                            }
                        }
                    } else {
                        null
                    }
                }
                if (m) {
                    modified = true
                    payload.write(b)
                } else {
                    payload.write(data, c.start, c.size)
                }
            } else {
                payload.write(data, c.start, c.size)
            }
        }
        return if (modified) buildBox("trak", payload.toByteArray()) to true else ByteArray(0) to false
    }

    private fun rewriteContainer(
        data: ByteArray,
        container: Box,
        transform: (Box) -> Pair<ByteArray, Boolean>?,
    ): Pair<ByteArray, Boolean> {
        val children = readBoxes(data, container.payloadStart, container.end)
        var modified = false
        val payload = ByteArrayOutputStream(container.size)
        for (c in children) {
            val res = transform(c)
            if (res != null && res.second) {
                modified = true
                payload.write(res.first)
            } else {
                payload.write(data, c.start, c.size)
            }
        }
        return if (modified) buildBox(container.type, payload.toByteArray()) to true else ByteArray(0) to false
    }

    private fun rewriteStsd(
        data: ByteArray,
        stsd: Box,
        trackId: Int,
        defaultSampleSize: Int,
        tracksOut: MutableMap<Int, TrackEncryptionInfo>,
    ): Pair<ByteArray, Boolean> {
        if (stsd.size - stsd.headerSize < 8) return ByteArray(0) to false
        val entriesStart = stsd.payloadStart + 8 // 4B version/flags + 4B entry_count
        val entries = readBoxes(data, entriesStart, stsd.end)
        var modified = false
        val payload = ByteArrayOutputStream(stsd.size)
        payload.write(data, stsd.payloadStart, 8)
        for (entry in entries) {
            if (entry.type in ENCRYPTED_SAMPLE_ENTRIES) {
                val (rewritten, changed) = rewriteSampleEntry(data, entry, trackId, defaultSampleSize, tracksOut)
                if (changed) {
                    modified = true
                    payload.write(rewritten)
                } else {
                    payload.write(data, entry.start, entry.size)
                }
            } else {
                payload.write(data, entry.start, entry.size)
            }
        }
        return if (modified) buildBox("stsd", payload.toByteArray()) to true else ByteArray(0) to false
    }

    private fun sampleEntryFixedHeaderLen(data: ByteArray, entry: Box): Int = when (entry.type) {
        "encv" -> 78
        "enca" -> {
            val version = if (entry.payloadStart + 10 <= entry.end) readU16(data, entry.payloadStart + 8) else 0
            when (version) {
                1 -> 44
                2 -> 64
                else -> 28
            }
        }
        else -> 8
    }

    private fun rewriteSampleEntry(
        data: ByteArray,
        entry: Box,
        trackId: Int,
        defaultSampleSize: Int,
        tracksOut: MutableMap<Int, TrackEncryptionInfo>,
    ): Pair<ByteArray, Boolean> {
        val fixedLen = sampleEntryFixedHeaderLen(data, entry)
        val childStart = entry.payloadStart + fixedLen
        if (childStart > entry.end) return ByteArray(0) to false
        val children = readBoxes(data, childStart, entry.end)
        var originalFormat: String? = null
        var schemeType = "cenc"
        var parsedInfo: TrackEncryptionInfo? = null
        var strippedSinf = false

        val payload = ByteArrayOutputStream(entry.size)
        payload.write(data, entry.payloadStart, fixedLen)
        for (child in children) {
            if (child.type == "sinf") {
                strippedSinf = true
                for (sinfChild in readBoxes(data, child.payloadStart, child.end)) {
                    when (sinfChild.type) {
                        "frma" -> if (sinfChild.size - sinfChild.headerSize >= 4) {
                            originalFormat = readFourcc(data, sinfChild.payloadStart)
                        }
                        "schm" -> if (sinfChild.size - sinfChild.headerSize >= 8) {
                            schemeType = readFourcc(data, sinfChild.payloadStart + 4)
                        }
                        "schi" -> {
                            for (schiChild in readBoxes(data, sinfChild.payloadStart, sinfChild.end)) {
                                if (schiChild.type == "tenc") {
                                    parsedInfo = parseTenc(data, schiChild, trackId, schemeType, defaultSampleSize)
                                }
                            }
                        }
                    }
                }
                payload.write(buildFreeBox(child.size))
            } else {
                payload.write(data, child.start, child.size)
            }
        }
        if (!strippedSinf) return ByteArray(0) to false
        val finalInfo = parsedInfo?.copy(schemeType = schemeType)
        if (finalInfo != null) {
            tracksOut[trackId] = finalInfo
        }
        val newType = originalFormat ?: entry.type
        return buildBox(newType, payload.toByteArray()) to true
    }

    private fun parseTenc(
        data: ByteArray,
        tenc: Box,
        trackId: Int,
        schemeType: String,
        defaultSampleSize: Int,
    ): TrackEncryptionInfo? {
        val p = tenc.payloadStart
        if (p + 24 > tenc.end) return null
        val version = data[p].toInt() and 0xFF
        val patternByte = if (version >= 1) data[p + 5].toInt() and 0xFF else 0
        val cryptByteBlock = (patternByte ushr 4) and 0x0F
        val skipByteBlock = patternByte and 0x0F
        val isProtected = (data[p + 6].toInt() and 0xFF) != 0
        val perSampleIvSize = data[p + 7].toInt() and 0xFF
        val kidHex = bytesToHex(data, p + 8, 16)
        var constantIv: ByteArray? = null
        if (isProtected && perSampleIvSize == 0 && p + 25 <= tenc.end) {
            val ivSize = data[p + 24].toInt() and 0xFF
            if (ivSize > 0 && p + 25 + ivSize <= tenc.end) {
                constantIv = data.copyOfRange(p + 25, p + 25 + ivSize)
            }
        }
        return TrackEncryptionInfo(
            trackId = trackId,
            schemeType = schemeType,
            isProtected = isProtected,
            perSampleIvSize = perSampleIvSize,
            defaultKidHex = kidHex,
            cryptByteBlock = cryptByteBlock,
            skipByteBlock = skipByteBlock,
            constantIv = constantIv,
            defaultSampleSize = defaultSampleSize,
        )
    }

    /**
     * Decrypts all `moof` + `mdat` fragments in [data] in-place using [keysByKid] and [lookupTrack].
     * Replaces `senc`/`saiz`/`saio` boxes in `moof` with same-size `free` boxes so all offsets stay intact.
     */
    fun processMediaSegment(
        data: ByteArray,
        keysByKid: Map<String, ByteArray>,
        lookupTrack: (trackId: Int) -> TrackEncryptionInfo?,
    ): ByteArray {
        val topBoxes = readBoxes(data, 0, data.size)
        if (topBoxes.none { it.type == "moof" }) return data

        for (moofIndex in topBoxes.indices) {
            val moof = topBoxes[moofIndex]
            if (moof.type != "moof") continue
            val mdat = topBoxes.drop(moofIndex + 1).firstOrNull { it.type == "mdat" }
            val moofChildren = readBoxes(data, moof.payloadStart, moof.end)
            for (traf in moofChildren) {
                if (traf.type != "traf") continue
                decryptTraf(data, moof, mdat, traf, keysByKid, lookupTrack)
            }
        }
        return data
    }

    private fun decryptTraf(
        buf: ByteArray,
        moof: Box,
        mdat: Box?,
        traf: Box,
        keysByKid: Map<String, ByteArray>,
        lookupTrack: (trackId: Int) -> TrackEncryptionInfo?,
    ): Boolean {
        val children = readBoxes(buf, traf.payloadStart, traf.end)
        val tfhd = children.firstOrNull { it.type == "tfhd" } ?: return false
        if (tfhd.size - tfhd.headerSize < 8) return false

        val tfhdFlags = readU24(buf, tfhd.payloadStart + 1)
        val trackId = readS32(buf, tfhd.payloadStart + 4)
        var tfhdPos = tfhd.payloadStart + 8
        var baseDataOffset: Long? = null
        if ((tfhdFlags and 0x000001) != 0 && tfhdPos + 8 <= tfhd.end) {
            baseDataOffset = readS64(buf, tfhdPos)
            tfhdPos += 8
        }
        if ((tfhdFlags and 0x000002) != 0) tfhdPos += 4 // sample-description-index
        if ((tfhdFlags and 0x000008) != 0) tfhdPos += 4 // default-sample-duration
        var tfhdDefaultSampleSize: Int? = null
        if ((tfhdFlags and 0x000010) != 0 && tfhdPos + 4 <= tfhd.end) {
            tfhdDefaultSampleSize = readS32(buf, tfhdPos)
        }

        val trackInfo = lookupTrack(trackId) ?: return false
        if (!trackInfo.isProtected) return false
        val keyBytes = keysByKid[trackInfo.defaultKidHex] ?: keysByKid[""] ?: return false

        val fallbackSampleSize = tfhdDefaultSampleSize ?: trackInfo.defaultSampleSize
        val truns = children.filter { it.type == "trun" }.mapNotNull { parseTrun(buf, it, fallbackSampleSize) }
        val totalSamples = truns.sumOf { it.sampleCount }
        if (totalSamples <= 0) return false

        val baseOffset = baseDataOffset?.toInt() ?: moof.start
        val senc = children.firstOrNull { it.type == "senc" }
        val saiz = children.firstOrNull { it.type == "saiz" }
        val saio = children.firstOrNull { it.type == "saio" }

        val auxList: List<SampleAux>? = when {
            senc != null -> parseSenc(buf, senc, trackInfo)
            saiz != null && saio != null -> parseSaioSaiz(buf, baseOffset, saiz, saio, trackInfo)
            trackInfo.perSampleIvSize == 0 && trackInfo.constantIv != null ->
                List(totalSamples) { SampleAux(trackInfo.constantIv, emptyList()) }
            else -> null
        }
        if (auxList == null || auxList.isEmpty()) return false

        var sampleCursor = 0
        var dataPos = mdat?.payloadStart ?: moof.end
        for (trun in truns) {
            if (trun.dataOffsetPresent) {
                dataPos = baseOffset + trun.dataOffset
            }
            for (i in 0 until trun.sampleCount) {
                val sampleSize = trun.sampleSizes[i]
                if (sampleSize > 0 && dataPos >= 0 && dataPos + sampleSize <= buf.size) {
                    val aux = auxList.getOrNull(sampleCursor)
                    if (aux != null) {
                        decryptSample(buf, dataPos, sampleSize, aux, trackInfo, keyBytes)
                    }
                }
                dataPos += sampleSize
                sampleCursor++
            }
        }

        // Neutralize senc/saiz/saio in-place as same-size `free` boxes so trun.data_offset stays exact
        for (c in children) {
            if (c.type in STRIP_MOOF_BOXES) {
                buf[c.start + 4] = 'f'.code.toByte()
                buf[c.start + 5] = 'r'.code.toByte()
                buf[c.start + 6] = 'e'.code.toByte()
                buf[c.start + 7] = 'e'.code.toByte()
                buf.fill(0, c.payloadStart, c.end)
            }
        }
        return true
    }

    private fun parseTrun(buf: ByteArray, trun: Box, defaultSampleSize: Int): TrunInfo? {
        if (trun.size - trun.headerSize < 8) return null
        val flags = readU24(buf, trun.payloadStart + 1)
        val sampleCount = readS32(buf, trun.payloadStart + 4)
        if (sampleCount < 0) return null
        var pos = trun.payloadStart + 8
        val dataOffsetPresent = (flags and 0x000001) != 0
        var dataOffset = 0
        if (dataOffsetPresent) {
            if (pos + 4 > trun.end) return null
            dataOffset = readS32(buf, pos)
            pos += 4
        }
        if ((flags and 0x000004) != 0) pos += 4 // first-sample-flags
        val hasDuration = (flags and 0x000100) != 0
        val hasSize = (flags and 0x000200) != 0
        val hasFlags = (flags and 0x000400) != 0
        val hasCto = (flags and 0x000800) != 0
        val sizes = IntArray(sampleCount)
        for (i in 0 until sampleCount) {
            if (hasDuration) pos += 4
            if (hasSize) {
                if (pos + 4 > trun.end) return null
                sizes[i] = readS32(buf, pos)
                pos += 4
            } else {
                sizes[i] = defaultSampleSize
            }
            if (hasFlags) pos += 4
            if (hasCto) pos += 4
        }
        return TrunInfo(sampleCount, dataOffsetPresent, dataOffset, sizes)
    }

    private fun parseSenc(buf: ByteArray, senc: Box, trackInfo: TrackEncryptionInfo): List<SampleAux>? {
        if (senc.size - senc.headerSize < 8) return null
        val flags = readU24(buf, senc.payloadStart + 1)
        val useSubsamples = (flags and 0x000002) != 0
        val sampleCount = readS32(buf, senc.payloadStart + 4)
        if (sampleCount < 0) return null
        var pos = senc.payloadStart + 8
        val ivSize = trackInfo.perSampleIvSize
        val out = ArrayList<SampleAux>(sampleCount)
        for (i in 0 until sampleCount) {
            val iv = if (ivSize > 0) {
                if (pos + ivSize > senc.end) return null
                buf.copyOfRange(pos, pos + ivSize).also { pos += ivSize }
            } else {
                trackInfo.constantIv ?: ByteArray(16)
            }
            val subsamples = if (useSubsamples) {
                if (pos + 2 > senc.end) return null
                val subCount = readU16(buf, pos)
                pos += 2
                val subs = ArrayList<Subsample>(subCount)
                for (j in 0 until subCount) {
                    if (pos + 6 > senc.end) return null
                    val clear = readU16(buf, pos)
                    val enc = readU32(buf, pos + 2).toInt()
                    pos += 6
                    subs.add(Subsample(clear, enc))
                }
                subs
            } else {
                emptyList()
            }
            out.add(SampleAux(iv, subsamples))
        }
        return out
    }

    private fun parseSaioSaiz(
        buf: ByteArray,
        baseOffset: Int,
        saiz: Box,
        saio: Box,
        trackInfo: TrackEncryptionInfo,
    ): List<SampleAux>? {
        if (saiz.size - saiz.headerSize < 9 || saio.size - saio.headerSize < 8) return null
        val saizFlags = readU24(buf, saiz.payloadStart + 1)
        var saizPos = saiz.payloadStart + 4
        if ((saizFlags and 1) != 0) saizPos += 8
        if (saizPos + 5 > saiz.end) return null
        val defaultInfoSize = buf[saizPos].toInt() and 0xFF
        val sampleCount = readS32(buf, saizPos + 1)
        saizPos += 5
        if (sampleCount < 0) return null
        val infoSizes = IntArray(sampleCount) { i ->
            if (defaultInfoSize != 0) defaultInfoSize
            else if (saizPos + i < saiz.end) buf[saizPos + i].toInt() and 0xFF else 0
        }

        val saioVersion = buf[saio.payloadStart].toInt() and 0xFF
        val saioFlags = readU24(buf, saio.payloadStart + 1)
        var saioPos = saio.payloadStart + 4
        if ((saioFlags and 1) != 0) saioPos += 8
        if (saioPos + 4 > saio.end) return null
        val entryCount = readS32(buf, saioPos)
        saioPos += 4
        if (entryCount <= 0) return null
        val offsets = LongArray(entryCount) { i ->
            if (saioVersion == 0) {
                if (saioPos + 4 > saio.end) return null
                readS32(buf, saioPos).toLong().also { saioPos += 4 }
            } else {
                if (saioPos + 8 > saio.end) return null
                readS64(buf, saioPos).also { saioPos += 8 }
            }
        }

        val ivSize = trackInfo.perSampleIvSize
        val out = ArrayList<SampleAux>(sampleCount)
        var runningOffset = baseOffset + offsets[0].toInt()
        for (i in 0 until sampleCount) {
            val auxSize = infoSizes[i]
            val entryStart = if (entryCount == sampleCount) baseOffset + offsets[i].toInt() else runningOffset
            if (entryStart < 0 || entryStart + auxSize > buf.size) return null
            var p = entryStart
            val iv = if (ivSize > 0 && auxSize >= ivSize) {
                buf.copyOfRange(p, p + ivSize).also { p += ivSize }
            } else {
                trackInfo.constantIv ?: ByteArray(16)
            }
            val subsamples = if (auxSize > ivSize + 2) {
                val subCount = readU16(buf, p)
                p += 2
                val subs = ArrayList<Subsample>(subCount)
                for (j in 0 until subCount) {
                    if (p + 6 > entryStart + auxSize) break
                    val clear = readU16(buf, p)
                    val enc = readU32(buf, p + 2).toInt()
                    p += 6
                    subs.add(Subsample(clear, enc))
                }
                subs
            } else {
                emptyList()
            }
            out.add(SampleAux(iv, subsamples))
            runningOffset += auxSize
        }
        return out
    }

    private fun padIv16(iv: ByteArray): ByteArray {
        if (iv.size == 16) return iv
        val padded = ByteArray(16)
        System.arraycopy(iv, 0, padded, 0, minOf(iv.size, 16))
        return padded
    }

    private fun decryptSample(
        buf: ByteArray,
        sampleOffset: Int,
        sampleSize: Int,
        aux: SampleAux,
        trackInfo: TrackEncryptionInfo,
        keyBytes: ByteArray,
    ) {
        val iv16 = padIv16(aux.iv)
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val scheme = trackInfo.schemeType.lowercase()
        when (scheme) {
            "cbcs", "cbc1" -> {
                val cryptBytes = if (scheme == "cbcs" && trackInfo.cryptByteBlock > 0 && trackInfo.skipByteBlock > 0) {
                    trackInfo.cryptByteBlock * 16
                } else 0
                val skipBytes = if (cryptBytes > 0) trackInfo.skipByteBlock * 16 else 0
                val ranges = if (aux.subsamples.isEmpty()) {
                    listOf(Subsample(0, sampleSize))
                } else {
                    aux.subsamples
                }
                var pos = sampleOffset
                val sampleEnd = sampleOffset + sampleSize
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                for (sub in ranges) {
                    pos += sub.clearBytes
                    val encLen = minOf(sub.protectedBytes, sampleEnd - pos)
                    if (encLen >= 16) {
                        cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                        if (cryptBytes > 0) {
                            var rem = encLen
                            var p = pos
                            while (rem >= 16) {
                                val toDecrypt = minOf(cryptBytes, (rem / 16) * 16)
                                if (toDecrypt > 0) {
                                    val dec = cipher.update(buf, p, toDecrypt)
                                    if (dec != null) System.arraycopy(dec, 0, buf, p, dec.size)
                                    p += toDecrypt
                                    rem -= toDecrypt
                                }
                                val toSkip = minOf(skipBytes, rem)
                                p += toSkip
                                rem -= toSkip
                            }
                        } else {
                            val blockLen = (encLen / 16) * 16
                            val dec = cipher.doFinal(buf, pos, blockLen)
                            System.arraycopy(dec, 0, buf, pos, blockLen)
                        }
                    }
                    pos += maxOf(sub.protectedBytes, 0)
                }
            }
            else -> {
                // AES-128-CTR (`cenc` / `cens`): single continuous CTR keystream across all protected subsamples of this sample
                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv16))
                if (aux.subsamples.isEmpty()) {
                    val dec = cipher.doFinal(buf, sampleOffset, sampleSize)
                    System.arraycopy(dec, 0, buf, sampleOffset, sampleSize)
                } else {
                    var pos = sampleOffset
                    val sampleEnd = sampleOffset + sampleSize
                    for (sub in aux.subsamples) {
                        pos += sub.clearBytes
                        val encLen = minOf(sub.protectedBytes, sampleEnd - pos)
                        if (encLen > 0) {
                            val dec = cipher.update(buf, pos, encLen)
                            if (dec != null && dec.size == encLen) {
                                System.arraycopy(dec, 0, buf, pos, encLen)
                            }
                        }
                        pos += maxOf(sub.protectedBytes, 0)
                    }
                }
            }
        }
    }
}
