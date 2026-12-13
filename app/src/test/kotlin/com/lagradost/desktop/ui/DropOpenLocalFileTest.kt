package com.lagradost.desktop.ui

import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DropOpenLocalFileTest {
    @Test
    fun localFileGeneratorEmitsTrustedExtractorUriAndSubtitles() = runBlocking {
        val dir = File.createTempFile("dropopen-test", "").also { it.delete(); it.mkdirs() }
        try {
            val video = File(dir, "sample clip.mp4").apply { writeBytes(ByteArray(0)) }
            val sub = File(dir, "sample clip.srt").apply { writeText("1\n00:00:00,000 --> 00:00:01,000\nHi\n") }

            val gen = DropOpen.localFileGenerator(video, listOf(sub))
            val emitted = mutableListOf<Pair<ExtractorLink?, ExtractorUri?>>()
            val subs = mutableListOf<SubtitleData>()

            val ok = gen.generateLinks(
                clearCache = false,
                sourceTypes = setOf(ExtractorLinkType.VIDEO),
                callback = { emitted += it },
                subtitleCallback = { subs += it },
                offset = 0,
                isCasting = false,
            )

            assertTrue(ok)
            assertEquals(1, emitted.size)
            assertNull(emitted[0].first, "Local dropped file must not be wrapped as an untrusted ExtractorLink")
            val uri = assertNotNull(emitted[0].second)
            assertEquals("sample clip", uri.name)
            assertTrue(uri.uri.toString().startsWith("file:///"), "Expected triple-slash file URI, got ${uri.uri}")
            assertEquals(1, subs.size)
            assertEquals("sample clip.srt", subs[0].originalName)
            assertTrue(subs[0].url.startsWith("file:///"), "Expected triple-slash subtitle URI, got ${subs[0].url}")
        } finally {
            dir.deleteRecursively()
        }
    }
}
