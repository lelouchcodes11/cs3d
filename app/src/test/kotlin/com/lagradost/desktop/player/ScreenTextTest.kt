package com.lagradost.desktop.player

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure parts of "Translate on-screen text": the OCR answer, the clean-up of Japanese lines, lines becoming sentences, the translation answer */
class ScreenTextTest {
    @Test
    fun theOcrAnswerIsRead() {
        val ocr = ScreenText.parse("""{"lang":"en-US","w":1280,"h":720,"lines":[{"t":"Durability: 1090 / 1090","x":149,"y":272,"w":349,"h":34}]}""")
        assertNull(ocr.error)
        assertEquals(1280f, ocr.w)
        assertEquals(720f, ocr.h)
        assertEquals(1, ocr.lines.size)
        assertEquals("Durability: 1090 / 1090", ocr.lines[0].t)
        assertEquals(272f, ocr.lines[0].y)
    }

    @Test
    fun aMissingLanguagePackIsReportedWithWhatIsThere() {
        val ocr = ScreenText.parse("""{"error":"no-engine","wanted":"ja","available":"en-GB,en-US"}""")
        assertEquals("no-engine", ocr.error)
        assertEquals("en-GB,en-US", ocr.available)
        assertTrue(ocr.lines.isEmpty())
    }

    @Test
    fun windowsSpacesBetweenJapaneseLettersAreTakenOut() {
        assertEquals("製作アイテムの適用", ScreenText.clean("製作 アイテム の 適用"))
        // between Latin words and between Latin and Japanese a space stays
        assertEquals("Lv 12 の敵", ScreenText.clean("Lv 12 の敵"))
        assertEquals("Hello  world".replace("  ", " "), ScreenText.clean("Hello  world"))
    }

    @Test
    fun linesUnderEachOtherAreOneSentenceAndFarOnesAreNot() {
        val lines = listOf(
            ScreenText.OcrLine("Chance to trigger", 100f, 100f, 300f, 30f),
            ScreenText.OcrLine("the skill Five Strikes", 100f, 134f, 280f, 30f),
            ScreenText.OcrLine("Durability: 1090", 100f, 400f, 250f, 30f),
            ScreenText.OcrLine("Status window", 700f, 100f, 200f, 30f),
        )
        val groups = ScreenText.merge(lines)
        assertEquals(3, groups.size)
        val sentence = groups.first { it.text.startsWith("Chance") }
        assertEquals("Chance to trigger the skill Five Strikes", sentence.text)
        assertEquals(2, sentence.lines)
        assertEquals(100f, sentence.x)
        assertEquals(64f, sentence.h)
    }

    @Test
    fun japaneseLinesAreJoinedWithoutASpace() {
        val groups = ScreenText.merge(listOf(ScreenText.OcrLine("製作アイテムの", 50f, 50f, 300f, 40f), ScreenText.OcrLine("適用される等級", 50f, 94f, 300f, 40f)))
        assertEquals(1, groups.size)
        assertEquals("製作アイテムの適用される等級", groups[0].text)
    }

    @Test
    fun theTranslationAnswerIsJoinedFromItsSegments() {
        val body = """[[["Durabilidad: ","Durability: ",null,null,3],["1090 / 1090","1090 / 1090",null,null,3]],null,"en"]"""
        assertEquals("Durabilidad: 1090 / 1090", ScreenText.parseTranslation(body))
    }

    @Test
    fun nonWindowsProblemForReturnsPlainProblemWithOpenLanguagesFalse() {
        val noEngine = ScreenText.problemFor("no-engine", "en-US", "ja", isWindows = false) as ScreenText.State.Problem
        assertEquals(false, noEngine.openLanguages)
        assertEquals(false, noEngine.autoClose)
        assertTrue(noEngine.title.contains("Windows"))

        val other = ScreenText.problemFor("unexpected", "", "ja", isWindows = false) as ScreenText.State.Problem
        assertEquals(false, other.openLanguages)

        // Windows behavior remains unchanged
        val winNoEngine = ScreenText.problemFor("no-engine", "en-US", "ja", isWindows = true) as ScreenText.State.Problem
        assertEquals(true, winNoEngine.openLanguages)
    }

    @Test
    fun nonWindowsReadReturnsPlainProblemWithoutInvokingPowerShell() {
        val state = kotlinx.coroutines.runBlocking { ScreenText.read(0L, isWindows = false) }
        val problem = state as ScreenText.State.Problem
        assertEquals(false, problem.openLanguages)
        assertEquals(false, problem.autoClose)
    }

    @Test
    fun portableChromeResizeMinSizeUsesPositiveBoundsAndFallsBackTo480x320() {
        assertEquals(java.awt.Dimension(480, 320), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(480, 320)))
        assertEquals(java.awt.Dimension(500, 360), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(500, 360)))
        assertEquals(java.awt.Dimension(400, 280), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(400, 280)))
        assertEquals(java.awt.Dimension(480, 320), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(0, 0)))
        assertEquals(java.awt.Dimension(480, 320), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(null))
        assertEquals(java.awt.Dimension(600, 320), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(600, 0)))
        assertEquals(java.awt.Dimension(480, 350), com.lagradost.desktop.ui.shell.effectiveResizeMinSize(java.awt.Dimension(-10, 350)))
    }

    @Test
    fun ocrScriptIgnoresPreExistingSameLengthTamperedFile() {
        val expected = ScreenText::class.java.getResourceAsStream("/ocr.ps1")!!.use { it.readBytes() }
        val dir = Files.createTempDirectory("cs3d-screen-text-test").toFile()
        var created: File? = null
        try {
            val marker = "# CANARY_MARKER\n".toByteArray(Charsets.UTF_8)
            val canaryBytes = ByteArray(expected.size) { i -> if (i < marker.size) marker[i] else ' '.code.toByte() }
            val predictable = File(dir, "ocr-${expected.contentHashCode().toUInt().toString(16)}.ps1")
            predictable.writeBytes(canaryBytes)
            assertEquals(expected.size.toLong(), predictable.length())

            created = ScreenText.createScriptFile(dir)
            assertTrue(created.isFile)
            assertNotEquals(predictable.canonicalPath, created.canonicalPath)
            val actualBytes = created.readBytes()
            assertFalse(String(actualBytes, Charsets.UTF_8).startsWith("# CANARY_MARKER"))
            assertContentEquals(expected, actualBytes)
        } finally {
            created?.delete()
            dir.deleteRecursively()
        }
    }

    @Test
    fun ocrScriptCreatesDistinctVerifiedFilesPerInvocation() {
        val expected = ScreenText::class.java.getResourceAsStream("/ocr.ps1")!!.use { it.readBytes() }
        val dir = Files.createTempDirectory("cs3d-screen-text-concurrent-test").toFile()
        var first: File? = null
        var second: File? = null
        try {
            first = ScreenText.createScriptFile(dir)
            second = ScreenText.createScriptFile(dir)
            assertNotEquals(first.canonicalPath, second.canonicalPath)
            assertContentEquals(expected, first.readBytes())
            assertContentEquals(expected, second.readBytes())
        } finally {
            first?.delete()
            second?.delete()
            dir.deleteRecursively()
        }
    }
}
