package com.lagradost.desktop.player

import com.lagradost.desktop.runtime.web.PrivateNetworkGuard
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CencDecryptorTest {
    private val videoKidHex = "11223344556677889900aabbccddeeff"
    private val videoKeyHex = "00112233445566778899aabbccddeeff"
    private val audioKidHex = "ffeeddccbbaa00998877665544332211"
    private val audioKeyHex = "ffeeddccbbaa99887766554433221100"

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val total = 8 + parts.sumOf { it.size }
        val out = ByteArrayOutputStream(total)
        out.write((total ushr 24) and 0xFF)
        out.write((total ushr 16) and 0xFF)
        out.write((total ushr 8) and 0xFF)
        out.write(total and 0xFF)
        out.write(type.toByteArray(Charsets.ISO_8859_1))
        for (p in parts) out.write(p)
        return out.toByteArray()
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray {
        val hdr = byteArrayOf(
            version.toByte(),
            ((flags ushr 16) and 0xFF).toByte(),
            ((flags ushr 8) and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
        )
        return box(type, hdr, *parts)
    }

    private fun u16(v: Int) = byteArrayOf(((v ushr 8) and 0xFF).toByte(), (v and 0xFF).toByte())
    private fun u32(v: Int) = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun buildInitSegment(
        trackId: Int,
        encType: String,
        origFourcc: String,
        schemeType: String,
        kidHex: String,
        perSampleIvSize: Int,
        cryptBlocks: Int = 0,
        skipBlocks: Int = 0,
        constantIv: ByteArray? = null,
    ): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(Charsets.ISO_8859_1), u32(0x200))
        val tkhdPayload = ByteArray(80)
        // version 0: track_ID at offset 8 inside payload after 4B version+flags (offset 12 from payloadStart)
        System.arraycopy(u32(trackId), 0, tkhdPayload, 8, 4)
        val tkhd = fullBox("tkhd", 0, 3, tkhdPayload)

        val frma = box("frma", origFourcc.toByteArray(Charsets.ISO_8859_1))
        val schm = fullBox("schm", 0, 0, schemeType.toByteArray(Charsets.ISO_8859_1), u32(0x00010000))
        val kidBytes = CencDecryptor.hexToBytes(kidHex)!!
        val tencPayload = ByteArrayOutputStream().apply {
            write(0) // reserved
            write(((cryptBlocks and 0xF) shl 4) or (skipBlocks and 0xF))
            write(1) // default_isProtected = 1
            write(perSampleIvSize)
            write(kidBytes)
            if (perSampleIvSize == 0 && constantIv != null) {
                write(constantIv.size)
                write(constantIv)
            }
        }.toByteArray()
        val tencVersion = if (cryptBlocks > 0 || skipBlocks > 0 || constantIv != null) 1 else 0
        val tenc = fullBox("tenc", tencVersion, 0, tencPayload)
        val schi = box("schi", tenc)
        val sinf = box("sinf", frma, schm, schi)

        val fixedHeader = if (encType == "encv") ByteArray(78) else ByteArray(28)
        val extraConfig = box(if (encType == "encv") "avcC" else "esds", byteArrayOf(1, 2, 3, 4))
        val sampleEntry = box(encType, fixedHeader, extraConfig, sinf)
        val stsd = fullBox("stsd", 0, 0, u32(1), sampleEntry)
        val stbl = box("stbl", stsd)
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", tkhd, mdia)
        val pssh = fullBox("pssh", 0, 0, ByteArray(20))
        val moov = box("moov", trak, pssh)
        return ftyp + moov
    }

    private fun buildMediaSegmentWithSenc(
        trackId: Int,
        sampleBytes: ByteArray,
        iv: ByteArray,
        subsamples: List<Pair<Int, Int>> = emptyList(),
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, u32(1))
        val tfhd = fullBox("tfhd", 0, 0x020000, u32(trackId))
        val sencFlags = if (subsamples.isNotEmpty()) 0x000002 else 0
        val sencBody = ByteArrayOutputStream().apply {
            write(u32(1)) // sample_count
            write(iv)
            if (subsamples.isNotEmpty()) {
                write(u16(subsamples.size))
                for ((clear, enc) in subsamples) {
                    write(u16(clear))
                    write(u32(enc))
                }
            }
        }.toByteArray()
        val senc = fullBox("senc", 0, sencFlags, sencBody)

        // Build trun placeholder first to measure moof size for accurate data_offset
        fun makeMoof(dataOffset: Int): ByteArray {
            val trun = fullBox("trun", 0, 0x000201, u32(1), u32(dataOffset), u32(sampleBytes.size))
            val traf = box("traf", tfhd, trun, senc)
            return box("moof", mfhd, traf)
        }
        val moofSize = makeMoof(0).size
        val moof = makeMoof(moofSize + 8) // +8 for mdat box header
        val mdat = box("mdat", sampleBytes)
        return moof + mdat
    }

    private fun buildMediaSegmentWithSaioSaizOnly(
        trackId: Int,
        sampleBytes: ByteArray,
        iv: ByteArray,
    ): ByteArray {
        val mfhd = fullBox("mfhd", 0, 0, u32(1))
        val tfhd = fullBox("tfhd", 0, 0x020000, u32(trackId))
        val saiz = fullBox("saiz", 0, 0, byteArrayOf(iv.size.toByte()), u32(1))
        // Store aux info (IV) in a uuid box right before mdat payload (inside moof? or at start of mdat)
        // Put IV at start of mdat, followed by sampleBytes
        val mdatPayload = iv + sampleBytes
        fun makeMoof(saioOffset: Int, dataOffset: Int): ByteArray {
            val saio = fullBox("saio", 0, 0, u32(1), u32(saioOffset))
            val trun = fullBox("trun", 0, 0x000201, u32(1), u32(dataOffset), u32(sampleBytes.size))
            val traf = box("traf", tfhd, trun, saiz, saio)
            return box("moof", mfhd, traf)
        }
        val moofSize = makeMoof(0, 0).size
        val moof = makeMoof(moofSize + 8, moofSize + 8 + iv.size)
        val mdat = box("mdat", mdatPayload)
        return moof + mdat
    }

    private fun encryptCtr(plain: ByteArray, keyHex: String, iv: ByteArray): ByteArray {
        val iv16 = ByteArray(16).also { System.arraycopy(iv, 0, it, 0, iv.size) }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(CencDecryptor.hexToBytes(keyHex)!!, "AES"), IvParameterSpec(iv16))
        return cipher.doFinal(plain)
    }

    private fun containsFourcc(bytes: ByteArray, fourcc: String): Boolean {
        val needle = fourcc.toByteArray(Charsets.ISO_8859_1)
        outer@ for (i in 0..bytes.size - 4) {
            for (j in 0 until 4) if (bytes[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    private fun extractMdatPayload(bytes: ByteArray): ByteArray {
        val needle = "mdat".toByteArray(Charsets.ISO_8859_1)
        for (i in 4..bytes.size - 4) {
            if (bytes[i] == needle[0] && bytes[i + 1] == needle[1] && bytes[i + 2] == needle[2] && bytes[i + 3] == needle[3]) {
                val size = ((bytes[i - 4].toInt() and 0xFF) shl 24) or
                    ((bytes[i - 3].toInt() and 0xFF) shl 16) or
                    ((bytes[i - 2].toInt() and 0xFF) shl 8) or
                    (bytes[i - 1].toInt() and 0xFF)
                return bytes.copyOfRange(i + 4, i - 4 + size)
            }
        }
        error("mdat not found")
    }

    @Test
    fun dashProxyDecryptsMultiKidVideoAndAudioSharingTrackId1IntoPlaintextFmp4() {
        // Video sample with 2 subsamples (clear 5 + enc 20, clear 3 + enc 17) encrypted with continuous CTR keystream
        val videoPlain = ByteArray(45) { (it + 10).toByte() }
        val videoIv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val videoCipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            val iv16 = ByteArray(16).also { System.arraycopy(videoIv, 0, it, 0, 8) }
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(CencDecryptor.hexToBytes(videoKeyHex)!!, "AES"), IvParameterSpec(iv16))
        }
        val videoEnc = videoPlain.copyOf()
        System.arraycopy(videoCipher.update(videoPlain, 5, 20), 0, videoEnc, 5, 20)
        System.arraycopy(videoCipher.update(videoPlain, 28, 17), 0, videoEnc, 28, 17)

        // Audio sample (whole-sample encryption, distinct KID & key, SAME track_ID = 1!)
        val audioPlain = ByteArray(32) { (0xA0 + it).toByte() }
        val audioIv = byteArrayOf(9, 8, 7, 6, 5, 4, 3, 2)
        val audioEnc = encryptCtr(audioPlain, audioKeyHex, audioIv)

        val videoInit = buildInitSegment(trackId = 1, encType = "encv", origFourcc = "avc1", schemeType = "cenc", kidHex = videoKidHex, perSampleIvSize = 8)
        val audioInit = buildInitSegment(trackId = 1, encType = "enca", origFourcc = "mp4a", schemeType = "cenc", kidHex = audioKidHex, perSampleIvSize = 8)
        val videoSeg = buildMediaSegmentWithSenc(trackId = 1, sampleBytes = videoEnc, iv = videoIv, subsamples = listOf(5 to 20, 3 to 17))
        val audioSeg = buildMediaSegmentWithSenc(trackId = 1, sampleBytes = audioEnc, iv = audioIv)

        val mpd = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static">
 <Period id="1">
  <AdaptationSet mimeType="video/mp4" contentType="video">
   <SegmentTemplate timescale="1000" initialization="video_init.mp4" media="video_${'$'}Number${'$'}.m4s"/>
   <Representation id="v1" bandwidth="1500000"/>
  </AdaptationSet>
  <AdaptationSet mimeType="audio/mp4" contentType="audio">
   <SegmentTemplate timescale="1000" initialization="audio_init.mp4" media="audio_${'$'}Number${'$'}.m4s"/>
   <Representation id="a1" bandwidth="128000"/>
  </AdaptationSet>
 </Period>
</MPD>""".toByteArray()

        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { ex ->
            val body = when (ex.requestURI.path) {
                "/stream.mpd" -> mpd
                "/video_init.mp4" -> videoInit
                "/audio_init.mp4" -> audioInit
                "/video_1.m4s" -> videoSeg
                "/audio_1.m4s" -> audioSeg
                else -> null
            }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.write(body)
            }
            ex.close()
        }
        server.start()
        val prevAllowed = PrivateNetworkGuard.testAllowedHosts
        PrivateNetworkGuard.testAllowedHosts = setOf("127.0.0.1")
        var wrapped: String? = null
        try {
            wrapped = DashProxy.wrap(
                url = "http://127.0.0.1:${server.address.port}/stream.mpd",
                headers = emptyMap(),
                clearKeys = mapOf(videoKidHex to videoKeyHex, audioKidHex to audioKeyHex),
            )
            val base = wrapped.substringBeforeLast('/') + "/"
            val client = OkHttpClient()

            // 1. Fetch manifest so DashProxy learns video/audio track patterns
            client.newCall(Request.Builder().url(wrapped).build()).execute().use { assertEquals(200, it.code) }

            // 2. Fetch BOTH init segments (both have track_ID=1); verify protection boxes stripped & fourcc restored
            val decVideoInit = client.newCall(Request.Builder().url("${base}video_init.mp4").build()).execute().use { it.body.bytes() }
            assertTrue(containsFourcc(decVideoInit, "avc1"), "encv must be restored to avc1")
            assertFalse(containsFourcc(decVideoInit, "encv"), "encv must not remain")
            assertFalse(containsFourcc(decVideoInit, "sinf"), "sinf must be stripped")
            assertFalse(containsFourcc(decVideoInit, "schi"), "schi must be stripped")
            assertFalse(containsFourcc(decVideoInit, "tenc"), "tenc must be stripped")
            assertFalse(containsFourcc(decVideoInit, "pssh"), "pssh must be stripped")

            val decAudioInit = client.newCall(Request.Builder().url("${base}audio_init.mp4").build()).execute().use { it.body.bytes() }
            assertTrue(containsFourcc(decAudioInit, "mp4a"), "enca must be restored to mp4a")
            assertFalse(containsFourcc(decAudioInit, "enca"), "enca must not remain")
            assertFalse(containsFourcc(decAudioInit, "sinf"), "sinf must be stripped")

            // 3. Fetch video & audio media segments; verify each decrypted with its own KID's key and senc stripped
            val decVideoSeg = client.newCall(Request.Builder().url("${base}video_1.m4s").build()).execute().use { it.body.bytes() }
            assertFalse(containsFourcc(decVideoSeg, "senc"), "senc must be neutralized")
            assertContentEquals(videoPlain, extractMdatPayload(decVideoSeg))

            val decAudioSeg = client.newCall(Request.Builder().url("${base}audio_1.m4s").build()).execute().use { it.body.bytes() }
            assertFalse(containsFourcc(decAudioSeg, "senc"), "senc must be neutralized")
            assertContentEquals(audioPlain, extractMdatPayload(decAudioSeg))
        } finally {
            PrivateNetworkGuard.testAllowedHosts = prevAllowed
            DashProxy.cancel(wrapped)
            server.stop(0)
        }
    }

    @Test
    fun cbcsPatternEncryptionWithConstantIvDecryptsCleanly() {
        val constantIv = ByteArray(16) { (it + 1).toByte() }
        // 1 crypt block (16 bytes), 1 skip block (16 bytes), 1 crypt block (16 bytes), 5 trailing clear bytes = 53 bytes
        val plain = ByteArray(53) { (it + 0x20).toByte() }
        val encrypted = plain.copyOf()
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(CencDecryptor.hexToBytes(videoKeyHex)!!, "AES"), IvParameterSpec(constantIv))
        val c1 = cipher.update(plain, 0, 16)
        System.arraycopy(c1, 0, encrypted, 0, 16)
        // bytes 16..31 skipped (clear)
        val c2 = cipher.update(plain, 32, 16)
        System.arraycopy(c2, 0, encrypted, 32, 16)
        // bytes 48..52 trailing <16 bytes remain clear

        val init = buildInitSegment(
            trackId = 1,
            encType = "encv",
            origFourcc = "avc1",
            schemeType = "cbcs",
            kidHex = videoKidHex,
            perSampleIvSize = 0,
            cryptBlocks = 1,
            skipBlocks = 1,
            constantIv = constantIv,
        )
        val seg = buildMediaSegmentWithSenc(trackId = 1, sampleBytes = encrypted, iv = ByteArray(0))
        val combined = init + seg
        val decrypted = CencDecryptor.processSegment(
            data = combined,
            keysByKid = mapOf(videoKidHex to CencDecryptor.hexToBytes(videoKeyHex)!!),
            lookupTrack = { null },
        )
        assertFalse(containsFourcc(decrypted, "sinf"))
        assertFalse(containsFourcc(decrypted, "senc"))
        assertContentEquals(plain, extractMdatPayload(decrypted))
    }

    @Test
    fun saioAndSaizWithoutSencDecryptsCleanly() {
        val plain = ByteArray(32) { (it + 0x40).toByte() }
        val iv = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte())
        val encrypted = encryptCtr(plain, videoKeyHex, iv)
        val init = buildInitSegment(trackId = 2, encType = "enca", origFourcc = "mp4a", schemeType = "cenc", kidHex = videoKidHex, perSampleIvSize = 8)
        val seg = buildMediaSegmentWithSaioSaizOnly(trackId = 2, sampleBytes = encrypted, iv = iv)

        val tracks = HashMap<Int, CencDecryptor.TrackEncryptionInfo>()
        CencDecryptor.processSegment(
            data = init,
            keysByKid = mapOf(videoKidHex to CencDecryptor.hexToBytes(videoKeyHex)!!),
            lookupTrack = { tracks[it] },
            onTracksParsed = { tracks.putAll(it) },
        )
        val decrypted = CencDecryptor.processSegment(
            data = seg,
            keysByKid = mapOf(videoKidHex to CencDecryptor.hexToBytes(videoKeyHex)!!),
            lookupTrack = { tracks[it] },
        )
        assertFalse(containsFourcc(decrypted, "saiz"))
        assertFalse(containsFourcc(decrypted, "saio"))
        val mdat = extractMdatPayload(decrypted)
        assertContentEquals(plain, mdat.copyOfRange(iv.size, mdat.size))
    }

    @Test
    fun processInitSegmentPreservesExactByteLengthWithFreePadding() {
        val init = buildInitSegment(
            trackId = 1,
            encType = "encv",
            origFourcc = "avc1",
            schemeType = "cenc",
            kidHex = videoKidHex,
            perSampleIvSize = 8,
        )
        val topLevelPssh = fullBox("pssh", 0, 0, ByteArray(24))
        val trailingSidx = fullBox("sidx", 0, 0, u32(1), u32(1000))
        val input = init + topLevelPssh + trailingSidx

        val result = CencDecryptor.processInitSegment(input)
        assertTrue(result.modified, "Init segment with sinf and pssh must be modified")
        assertEquals(input.size, result.bytes.size, "free-box padding must preserve exact byte length for SegmentBase offsets")
        assertTrue(containsFourcc(result.bytes, "avc1"), "encv must be restored to avc1")
        assertTrue(containsFourcc(result.bytes, "free"), "stripped sinf/pssh must be padded with free boxes")
        assertFalse(containsFourcc(result.bytes, "sinf"), "sinf must be stripped")
        assertFalse(containsFourcc(result.bytes, "pssh"), "pssh must be stripped")
        // Trailing sidx box must remain at the exact same byte offset
        val sidxOffset = init.size + topLevelPssh.size
        assertContentEquals(trailingSidx, result.bytes.copyOfRange(sidxOffset, result.bytes.size))
    }

    @Test
    fun processMediaSegmentDecryptsInPlaceWithoutCopying() {
        val plain = ByteArray(48) { (it + 0x11).toByte() }
        val iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val encrypted = encryptCtr(plain, videoKeyHex, iv)
        val init = buildInitSegment(
            trackId = 1,
            encType = "encv",
            origFourcc = "avc1",
            schemeType = "cenc",
            kidHex = videoKidHex,
            perSampleIvSize = 8,
        )
        val parsed = CencDecryptor.processInitSegment(init).tracks
        val seg = buildMediaSegmentWithSenc(trackId = 1, sampleBytes = encrypted, iv = iv)

        val decrypted = CencDecryptor.processMediaSegment(
            data = seg,
            keysByKid = mapOf(videoKidHex to CencDecryptor.hexToBytes(videoKeyHex)!!),
            lookupTrack = { parsed[it] },
        )
        assertTrue(decrypted === seg, "processMediaSegment must decrypt in place without allocating a second copy")
        assertFalse(containsFourcc(decrypted, "senc"), "senc must be neutralized in place")
        assertContentEquals(plain, extractMdatPayload(decrypted))
    }
}
